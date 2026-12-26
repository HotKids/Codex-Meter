package me.pipi.codexmeter;

import dev.bennett.codexmeter.UsageSnapshot;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import java.io.OutputStream;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import javax.net.ssl.HttpsURLConnection;

/**
 * Refreshes Codex usage for the app, widgets, and notifications, and owns the
 * authenticated ChatGPT backend transport that {@link ResetCreditApi} shares.
 */
public final class UsageApi {
    /** Serializes backend calls; sign-out uses the separate, short local commit boundary. */
    static final Object NETWORK_LOCK = new Object();
    private static final Object SESSION_LOCK = new Object();
    private static long sessionGeneration;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 25_000;
    private static final int MAX_MESSAGE_LENGTH = 240;
    private static boolean cookiesInstalled;

    private UsageApi() {
    }

    @FunctionalInterface
    interface CheckedAction {
        void run() throws Exception;
    }

    /** A request belongs to the session that queued it, even if HTTP ignores interruption. */
    static final class Session {
        private final long generation;
        private boolean cancelled;

        private Session(long generation) {
            this.generation = generation;
        }

        boolean isCurrent() {
            synchronized (SESSION_LOCK) {
                return !cancelled && generation == sessionGeneration
                        && !Thread.currentThread().isInterrupted();
            }
        }

        void requireCurrent() {
            if (!isCurrent()) {
                throw new CancellationException("Usage session is no longer current");
            }
        }

        void commit(CheckedAction action) throws Exception {
            synchronized (SESSION_LOCK) {
                requireCurrent();
                action.run();
            }
        }

        void cancel() {
            synchronized (SESSION_LOCK) {
                cancelled = true;
            }
        }
    }

    static Session session() {
        synchronized (SESSION_LOCK) {
            return new Session(sessionGeneration);
        }
    }

    /** Invalidates pending requests without waiting for any remote request to finish. */
    static AuthTokens signOut(Context context) {
        synchronized (SESSION_LOCK) {
            sessionGeneration++;
            AuthTokens previous = SecureTokenStore.load(context);
            SecureTokenStore.clear(context);
            AppPreferences.clearSnapshot(context);
            AppPreferences.setOAuthPending(context, false, "");
            RefreshScheduler.cancelAll(context);
            ResetAlertScheduler.cancelAll(context);
            return previous;
        }
    }

    public static UsageSnapshot refreshAndCache(Context context) throws Exception {
        return refreshAndCache(context, session());
    }

    static UsageSnapshot refreshAndCache(Context context, Session session) throws Exception {
        return refreshUsageAndCredits(context, session).snapshot;
    }

    static final class RefreshResult {
        final UsageSnapshot snapshot;
        final boolean creditsUpdated;

        RefreshResult(UsageSnapshot snapshot, boolean creditsUpdated) {
            this.snapshot = snapshot;
            this.creditsUpdated = creditsUpdated;
        }
    }

    static RefreshResult refreshUsageAndCredits(Context context, Session session) throws Exception {
        long started = SystemClock.elapsedRealtime();
        DiagnosticLog.info(context, "refresh", "usage_refresh_started");
        RefreshResult result;
        try {
            synchronized (NETWORK_LOCK) {
                session.requireCurrent();
                result = refreshAndCacheLocked(context, session);
            }
        } catch (CancellationException exception) {
            DiagnosticLog.info(context, "refresh", "usage_refresh_cancelled");
            throw exception;
        } catch (Exception exception) {
            session.requireCurrent();
            DiagnosticLog.error(context, "refresh", "usage_refresh_failed", exception,
                    "duration_ms", SystemClock.elapsedRealtime() - started);
            throw exception;
        }
        UsageSnapshot snapshot = result.snapshot;
        DiagnosticLog.info(context, "refresh", "usage_refresh_succeeded",
                "duration_ms", SystemClock.elapsedRealtime() - started,
                "five_hour", snapshot.fiveHour != null,
                "weekly", snapshot.weekly != null,
                "monthly", snapshot.monthly != null,
                "additional_limits", snapshot.additionalLimits.size());
        return result;
    }

    private static RefreshResult refreshAndCacheLocked(Context context, Session session)
            throws Exception {
        installCookieManager();
        AuthTokens tokens = usableTokens(context, session);
        Response response = requestUsage(context, tokens);
        session.requireCurrent();
        if (response.status == HttpURLConnection.HTTP_UNAUTHORIZED) {
            DiagnosticLog.warn(context, "auth", "usage_token_rejected_refreshing");
            tokens = refreshAndSave(context, tokens, session);
            response = requestUsage(context, tokens);
            session.requireCurrent();
        }
        recordAuthenticationRejection(context, response, session);
        if (!response.isSuccessful()) {
            throw usageFailure(context, response);
        }
        UsageSnapshot snapshot = UsageParser.parse(response.body, System.currentTimeMillis());
        if (!snapshot.hasDisplayableData()) {
            throw OAuthClient.userError(context, R.string.auth_error_usage_unrecognized);
        }
        session.commit(() -> {
            UsageSnapshot previous = AppPreferences.loadSnapshot(context);
            if (!AppPreferences.saveSnapshot(context, snapshot)) {
                throw OAuthClient.userError(context, R.string.auth_error_usage_not_saved);
            }
            AppPreferences.setReauthenticationRequired(context, false);
            UsageHistoryRecorder.record(context, snapshot);
            notifyUsageUpdated(context);
            NowBarManager.onUsageUpdated(context, snapshot);
            ResetNotificationManager.onUsageUpdated(context, previous, snapshot);
            try {
                ResetAlertScheduler.scheduleFromSnapshot(context, snapshot);
            } catch (RuntimeException exception) {
                DiagnosticLog.error(context, "scheduler", "reset_alert_schedule_failed", exception);
            }
        });
        boolean creditsUpdated = refreshResetCredits(context, snapshot, tokens, session);
        if (creditsUpdated) {
            // Auxiliary authorization must recover before another expiry alert can fire.
            session.commit(() -> ResetNotificationManager
                    .onAuthenticationStateChanged(context, false));
        }
        return new RefreshResult(snapshot, creditsUpdated);
    }

    static void notifyUsageUpdated(Context context) {
        try {
            context.sendBroadcast(new Intent(AppConstants.ACTION_USAGE_UPDATED)
                    .setPackage(context.getPackageName()), AppConstants.INTERNAL_PERMISSION);
        } catch (RuntimeException exception) {
            DiagnosticLog.error(context, "refresh", "usage_update_broadcast_failed", exception);
        }
    }

    private static Exception usageFailure(Context context, Response response) {
        if (response.status == HttpURLConnection.HTTP_UNAUTHORIZED) {
            return OAuthClient.responseError(context, response.body, R.string.auth_error_session_expired);
        }
        if (response.status == HttpURLConnection.HTTP_FORBIDDEN) {
            return OAuthClient.responseError(context, response.body,
                    R.string.auth_error_usage_denied);
        }
        if (response.status == HttpURLConnection.HTTP_NOT_FOUND) {
            return OAuthClient.responseError(context, response.body,
                    R.string.auth_error_usage_endpoint_unavailable);
        }
        return OAuthClient.responseError(context, response.body, R.string.auth_error_usage_http,
                response.status);
    }

    /** A reset-credit failure must not fail the usage refresh that already succeeded. */
    private static boolean refreshResetCredits(Context context, UsageSnapshot snapshot,
            AuthTokens tokens, Session session) throws Exception {
        try {
            ResetCreditApi.refreshAndCacheLocked(context, tokens, session);
            return true;
        } catch (CancellationException exception) {
            throw exception;
        } catch (Exception exception) {
            session.commit(() -> {
                DiagnosticLog.error(context, "refresh", "reset_credit_side_refresh_failed",
                        exception);
                ResetNotificationManager.onResetCreditSummaryUpdated(context,
                        snapshot.resetCreditsAvailable);
                AppPreferences.setResetCreditsError(context, safeMessage(context, exception));
            });
            return false;
        }
    }

    /** Loads the stored credentials, refreshing them first when they are about to expire. */
    static AuthTokens usableTokens(Context context) throws Exception {
        return usableTokens(context, session());
    }

    static AuthTokens usableTokens(Context context, Session session) throws Exception {
        AuthTokens tokens;
        synchronized (SESSION_LOCK) {
            session.requireCurrent();
            tokens = SecureTokenStore.load(context);
        }
        if (tokens == null) {
            throw OAuthClient.userError(context, R.string.auth_error_sign_in_required);
        }
        if (!tokens.shouldRefresh(System.currentTimeMillis())) {
            return tokens;
        }
        DiagnosticLog.info(context, "auth", "token_refresh_due");
        return refreshAndSave(context, tokens, session);
    }

    /** Exchanges the refresh token and persists the result before anything uses it. */
    static AuthTokens refreshAndSave(Context context, AuthTokens tokens) throws Exception {
        return refreshAndSave(context, tokens, session());
    }

    static AuthTokens refreshAndSave(Context context, AuthTokens tokens, Session session)
            throws Exception {
        synchronized (NETWORK_LOCK) {
            session.requireCurrent();
            try {
                AuthTokens refreshed = OAuthClient.refresh(context, tokens);
                // Refresh-token acceptance alone does not establish restored usage access.
                session.commit(() -> saveTokensLocked(context, refreshed, () -> {}, false));
                return refreshed;
            } catch (OAuthClient.TokenEndpointException exception) {
                if (exception.rejectsRefreshToken()) {
                    session.commit(() -> AppPreferences
                            .setReauthenticationRequired(context, true));
                }
                throw exception;
            }
        }
    }

    static void saveTokens(Context context, AuthTokens tokens) throws Exception {
        saveTokens(context, tokens, () -> {});
    }

    static void saveTokens(Context context, AuthTokens tokens, Runnable onCredentialsCommitted)
            throws Exception {
        saveTokens(context, tokens, onCredentialsCommitted, session());
    }

    static Session saveTokens(Context context, AuthTokens tokens, Runnable onCredentialsCommitted,
            Session expected) throws Exception {
        synchronized (SESSION_LOCK) {
            expected.requireCurrent();
            saveTokensLocked(context, tokens, onCredentialsCommitted, true);
            return session();
        }
    }

    /** Caller holds the local session commit boundary; new credentials invalidate older HTTP. */
    private static void saveTokensLocked(Context context, AuthTokens tokens,
            Runnable onCredentialsCommitted, boolean signInCompleted) throws Exception {
        AuthTokens previous = SecureTokenStore.load(context);
        SecureTokenStore.save(context, tokens);
        if (signInCompleted) {
            sessionGeneration++;
        }
        onCredentialsCommitted.run();
        if (accountChanged(previous, tokens)) {
            AppPreferences.clearSnapshot(context);
        }
        AppPreferences.setReauthenticationRequired(context, false);
        if (signInCompleted) {
            ResetNotificationManager.onAuthenticationStateChanged(context, false);
        }
    }

    private static boolean accountChanged(AuthTokens previous, AuthTokens replacement) {
        if (previous == null) {
            return false;
        }
        if (!previous.accountId.isEmpty() && !replacement.accountId.isEmpty()) {
            return !previous.accountId.equals(replacement.accountId);
        }
        return !previous.email.isEmpty() && !replacement.email.isEmpty()
                && !previous.email.equalsIgnoreCase(replacement.email);
    }

    /** Call only after the access-token refresh retry; an initial 401 may be recoverable. */
    static void recordAuthenticationRejection(Context context, Response response) throws Exception {
        recordAuthenticationRejection(context, response, session());
    }

    static void recordAuthenticationRejection(Context context, Response response, Session session)
            throws Exception {
        if (response.status == HttpURLConnection.HTTP_UNAUTHORIZED) {
            session.commit(() -> AppPreferences.setReauthenticationRequired(context, true));
        }
    }

    private static Response requestUsage(Context context, AuthTokens tokens) throws Exception {
        // Usage requests have never reported request_bytes; keep their diagnostics unchanged.
        return send(context, "usage", "GET", AppConstants.USAGE_URL, tokens, null, false);
    }

    /**
     * Sends one authenticated backend request, writing {@code payload} as JSON when present,
     * and records its network diagnostics under {@code operation}.
     */
    static Response send(Context context, String operation, String method, String url,
            AuthTokens tokens, byte[] payload) throws Exception {
        return send(context, operation, method, url, tokens, payload, true);
    }

    static Response send(Context context, String operation, String method, String url,
            AuthTokens tokens, byte[] payload, boolean logRequestBytes) throws Exception {
        HttpsURLConnection connection =
                (HttpsURLConnection) URI.create(url).toURL().openConnection();
        long started = SystemClock.elapsedRealtime();
        if (logRequestBytes) {
            DiagnosticLog.info(context, "network", "request_started",
                    "operation", operation,
                    "method", method,
                    "url", DiagnosticSanitizer.safeUrl(url),
                    "request_bytes", payload == null ? 0 : payload.length);
        } else {
            DiagnosticLog.info(context, "network", "request_started",
                    "operation", operation,
                    "method", method,
                    "url", DiagnosticSanitizer.safeUrl(url));
        }
        try {
            applyHeaders(connection, tokens);
            connection.setRequestMethod(method);
            if (payload != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setFixedLengthStreamingMode(payload.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(payload);
                }
            }
            int status = connection.getResponseCode();
            String body = OAuthClient.readBody(context, connection, status);
            DiagnosticLog.info(context, "network", "request_finished",
                    "operation", operation,
                    "status", status,
                    "duration_ms", SystemClock.elapsedRealtime() - started,
                    "response_bytes", body.getBytes(StandardCharsets.UTF_8).length);
            return new Response(status, body);
        } catch (Exception exception) {
            DiagnosticLog.error(context, "network", "request_failed", exception,
                    "operation", operation,
                    "duration_ms", SystemClock.elapsedRealtime() - started);
            throw exception;
        } finally {
            connection.disconnect();
        }
    }

    static void applyHeaders(HttpsURLConnection connection, AuthTokens tokens) {
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Authorization", "Bearer " + tokens.accessToken);
        connection.setRequestProperty("User-Agent", AppConstants.userAgent());
        connection.setRequestProperty("originator", AppConstants.ORIGINATOR);
        if (!tokens.accountId.isEmpty()) {
            connection.setRequestProperty("ChatGPT-Account-Id", tokens.accountId);
        }
    }

    static void installCookieManager() {
        if (cookiesInstalled) {
            return;
        }
        try {
            if (CookieHandler.getDefault() == null) {
                CookieHandler.setDefault(
                        new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER));
            }
        } catch (Exception ignored) {
            // Requests still work without a shared cookie jar.
        }
        cookiesInstalled = true;
    }

    /**
     * Bounds localized display text before persisting it for the app and widgets.
     */
    static String safeMessage(Context context, Exception exception) {
        String message = OAuthClient.localizedMessage(context, exception,
                R.string.auth_error_reset_credits_refresh_failed);
        String trimmed = message.trim();
        return trimmed.length() > MAX_MESSAGE_LENGTH
                ? trimmed.substring(0, MAX_MESSAGE_LENGTH) : trimmed;
    }

    /** Status and body of a backend response; a missing body reads as empty. */
    static final class Response {
        final String body;
        final int status;

        Response(int status, String body) {
            this.status = status;
            this.body = body == null ? "" : body;
        }

        boolean isSuccessful() {
            return OAuthClient.isSuccessful(status);
        }
    }
}
