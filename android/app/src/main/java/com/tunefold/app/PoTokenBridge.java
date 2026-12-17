package com.tunefold.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Android BotGuard PO-token provider.
 *
 * <p>YouTube requires PO tokens for player requests. The desktop build uses the
 * external {@code rustypipe-botguard} binary; Android has no prebuilt V8
 * runtime, so this bridge runs YouTube's BotGuard JavaScript inside a hidden
 * WebView and exposes the minted tokens to Rust through JNI.
 */
public final class PoTokenBridge {
    private static final String TAG = "Tunefold";
    private static final String ASSET_NAME = "po_token.html";
    private static final String CREATE_URL = "https://www.youtube.com/api/jnn/v1/Create";
    private static final String GENERATE_URL = "https://www.youtube.com/api/jnn/v1/GenerateIT";
    private static final String REQUEST_KEY = "O43z0dpjhgX20SCx4KAo";
    private static final String GOOG_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw";
    private static final String CONTENT_TYPE = "application/json+protobuf";
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    private static final long INIT_TIMEOUT_MS = 25000;
    private static final long MINT_TIMEOUT_MS = 20000;
    private static final long EXPIRY_MARGIN_MS = 5 * 60 * 1000L;

    private static final Object LOCK = new Object();
    private static Context appContext;
    private static PoTokenClient client;

    private PoTokenBridge() {}

    static void initialize(Context context) {
        synchronized (LOCK) {
            if (context != null) appContext = context.getApplicationContext();
            if (client != null) {
                client.close();
                client = null;
            }
        }
    }

    /** Called from Rust through JNI. Returns space-separated tokens, or null on failure. */
    static String mintTokens(String[] identifiers) {
        if (identifiers == null || identifiers.length == 0) return "";
        PoTokenClient current;
        synchronized (LOCK) {
            if (appContext == null) return null;
            if (client == null) client = new PoTokenClient(appContext);
            current = client;
        }
        return current.mint(identifiers);
    }

    private static final class CachedToken {
        final String token;
        final long expiresAtMs;

        CachedToken(String token, long expiresAtMs) {
            this.token = token;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final class ChallengeData {
        final String interpreterScript;
        final String program;
        final String globalName;

        ChallengeData(String interpreterScript, String program, String globalName) {
            this.interpreterScript = interpreterScript;
            this.program = program;
            this.globalName = globalName;
        }
    }

    private static final class JsBridge {
        private final PoTokenClient client;

        JsBridge(PoTokenClient client) {
            this.client = client;
        }

        @JavascriptInterface public void downloadAndRunBotguard() {
            client.downloadAndRunBotguard();
        }

        @JavascriptInterface public void onRunBotguardResult(String response) {
            client.onRunBotguardResult(response);
        }

        @JavascriptInterface public void onMinterReady() {
            client.onMinterReady();
        }

        @JavascriptInterface public void onTokensResult(String requestId, String tokens) {
            client.onTokensResult(requestId, tokens);
        }

        @JavascriptInterface public void onTokensError(String requestId, String error) {
            client.onTokensError(requestId, error);
        }

        @JavascriptInterface public void onError(String error) {
            client.failAll("BotGuard JavaScript error: " + error);
        }
    }

    private static final class PoTokenClient {
        private final Context context;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final Map<String, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
        private final Map<String, CachedToken> cache = new HashMap<>();
        private final Object stateLock = new Object();
        private final Object mintLock = new Object();

        private WebView webView;
        private volatile String userAgent;
        private boolean dead;
        private long expiresAtMs;
        private long generation;
        private CompletableFuture<Void> readyFuture;

        PoTokenClient(Context context) {
            this.context = context;
        }

        String mint(String[] identifiers) {
            synchronized (mintLock) {
                long now = System.currentTimeMillis();
                String[] tokens = new String[identifiers.length];
                List<String> missing = new ArrayList<>();
                synchronized (cache) {
                    for (int i = 0; i < identifiers.length; i++) {
                        CachedToken cached = cache.get(identifiers[i]);
                        if (cached != null && now < cached.expiresAtMs && now < expiresAtMs) {
                            tokens[i] = cached.token;
                        } else {
                            missing.add(identifiers[i]);
                        }
                    }
                }
                if (missing.isEmpty()) return joinTokens(tokens);
                try {
                    CompletableFuture<Void> ready = ensureReady();
                    ready.get(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    Map<String, String> minted = requestTokens(missing);
                    synchronized (cache) {
                        long expiry = expiresAtMs;
                        for (String ident : missing) {
                            String token = minted.get(ident);
                            if (token == null) throw new IOException("BotGuard returned no token");
                            cache.put(ident, new CachedToken(token, expiry));
                        }
                    }
                    for (int i = 0; i < identifiers.length; i++) {
                        if (tokens[i] != null) continue;
                        tokens[i] = minted.get(identifiers[i]);
                        if (tokens[i] == null) throw new IOException("BotGuard returned no token");
                    }
                    return joinTokens(tokens);
                } catch (Exception error) {
                    Log.w(TAG, "event=PO_TOKEN_ERROR error=" + error.getMessage());
                    if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                    return null;
                }
            }
        }

        private static String joinTokens(String[] tokens) {
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < tokens.length; i++) {
                if (i > 0) builder.append(' ');
                if (tokens[i] != null) builder.append(tokens[i]);
            }
            return builder.toString();
        }

        private CompletableFuture<Void> ensureReady() {
            synchronized (stateLock) {
                long now = System.currentTimeMillis();
                if (!dead && readyFuture != null && !readyFuture.isDone()) return readyFuture;
                if (!dead && readyFuture != null && readyFuture.isDone()
                        && !readyFuture.isCompletedExceptionally() && now < expiresAtMs) {
                    return readyFuture;
                }
                dead = false;
                expiresAtMs = Long.MAX_VALUE;
                final long gen = ++generation;
                final CompletableFuture<Void> future = new CompletableFuture<>();
                readyFuture = future;
                main.post(() -> startOnMain(gen, future));
                return future;
            }
        }

        @SuppressLint("SetJavaScriptEnabled")
        private void startOnMain(long gen, CompletableFuture<Void> future) {
            synchronized (stateLock) {
                if (gen != generation) return;
                if (webView != null) {
                    try {
                        webView.destroy();
                    } catch (Exception ignored) {}
                    webView = null;
                }
                String html;
                try {
                    html = readAsset(ASSET_NAME);
                } catch (IOException error) {
                    future.completeExceptionally(error);
                    dead = true;
                    readyFuture = null;
                    return;
                }
                WebView view = new WebView(context);
                WebSettings settings = view.getSettings();
                settings.setJavaScriptEnabled(true);
                settings.setBlockNetworkLoads(true);
                settings.setAllowFileAccess(false);
                settings.setAllowContentAccess(false);
                settings.setJavaScriptCanOpenWindowsAutomatically(false);
                settings.setSupportMultipleWindows(false);
                settings.setDomStorageEnabled(false);
                view.addJavascriptInterface(new JsBridge(this), "TunefoldPoToken");
                view.setWebChromeClient(new WebChromeClient());
                view.setWebViewClient(new WebViewClient() {
                    @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                        failAll("BotGuard WebView renderer exited");
                        return true;
                    }
                });
                userAgent = settings.getUserAgentString();
                webView = view;
                String bootstrap = html.replace("</script>",
                        "\nTunefoldPoToken.downloadAndRunBotguard();</script>");
                view.loadDataWithBaseURL("https://www.youtube.com", bootstrap,
                        "text/html", "utf-8", null);
            }
        }

        private String readAsset(String name) throws IOException {
            try (InputStream input = context.getAssets().open(name)) {
                return readLimited(input, MAX_BODY_BYTES);
            }
        }

        private void evaluate(String script) {
            Runnable task = () -> {
                WebView view;
                synchronized (stateLock) {
                    view = webView;
                }
                if (view != null) view.evaluateJavascript(script, null);
            };
            if (Looper.myLooper() == Looper.getMainLooper()) task.run();
            else main.post(task);
        }

        void downloadAndRunBotguard() {
            try {
                String ua = userAgent;
                if (ua == null) throw new IOException("WebView user agent unavailable");
                String body = new JSONArray().put(REQUEST_KEY).toString();
                String responseBody = postJson(CREATE_URL, body, ua);
                ChallengeData challenge = parseChallenge(responseBody, ua);
                JSONObject data = new JSONObject();
                JSONObject interpreter = new JSONObject();
                interpreter.put("privateDoNotAccessOrElseSafeScriptWrappedValue",
                        challenge.interpreterScript);
                data.put("interpreterJavascript", interpreter);
                data.put("program", challenge.program);
                data.put("globalName", challenge.globalName);
                String script = "try { const data = " + data + ";"
                        + " runBotGuard(data).then(function(result) {"
                        + " globalThis.webPoSignalOutput = result.webPoSignalOutput;"
                        + " TunefoldPoToken.onRunBotguardResult(result.botguardResponse);"
                        + " }).catch(function(error) {"
                        + " TunefoldPoToken.onError(String(error));"
                        + " }); } catch (error) { TunefoldPoToken.onError(String(error)); }";
                evaluate(script);
            } catch (Exception error) {
                failAll("BotGuard challenge failed: " + error.getMessage());
            }
        }

        void onRunBotguardResult(String botguardResponse) {
            try {
                String ua = userAgent;
                if (ua == null) throw new IOException("WebView user agent unavailable");
                String body = new JSONArray()
                        .put(REQUEST_KEY)
                        .put(botguardResponse)
                        .toString();
                String responseBody = postJson(GENERATE_URL, body, ua);
                JSONArray response = new JSONArray(responseBody);
                String integrityToken = response.getString(0);
                long lifetimeSeconds = response.getLong(1);
                long lifetimeMs = Math.max(60000L,
                        lifetimeSeconds * 1000L - EXPIRY_MARGIN_MS);
                synchronized (stateLock) {
                    expiresAtMs = System.currentTimeMillis() + lifetimeMs;
                }
                String script = "try { createPoTokenMinter(webPoSignalOutput, "
                        + JSONObject.quote(integrityToken) + ").then(function() {"
                        + " TunefoldPoToken.onMinterReady();"
                        + " }).catch(function(error) {"
                        + " TunefoldPoToken.onError(String(error));"
                        + " }); } catch (error) { TunefoldPoToken.onError(String(error)); }";
                evaluate(script);
            } catch (Exception error) {
                failAll("BotGuard integrity failed: " + error.getMessage());
            }
        }

        void onMinterReady() {
            CompletableFuture<Void> future;
            synchronized (stateLock) {
                dead = false;
                future = readyFuture;
            }
            if (future != null) future.complete(null);
        }

        private Map<String, String> requestTokens(List<String> identifiers) throws Exception {
            String requestId = "r" + System.nanoTime();
            CompletableFuture<String> future = new CompletableFuture<>();
            pending.put(requestId, future);
            JSONArray array = new JSONArray();
            for (String identifier : identifiers) array.put(identifier);
            String script = "mintTokenBatch(" + JSONObject.quote(requestId) + ", "
                    + array + ");";
            evaluate(script);
            try {
                String joined = future.get(MINT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                String[] parts = joined.split(" ", -1);
                if (parts.length != identifiers.size()) {
                    throw new IOException("BotGuard token count mismatch");
                }
                Map<String, String> result = new HashMap<>();
                for (int i = 0; i < identifiers.size(); i++) {
                    if (parts[i].isEmpty()) throw new IOException("BotGuard returned empty token");
                    result.put(identifiers.get(i), parts[i]);
                }
                return result;
            } catch (TimeoutException error) {
                pending.remove(requestId);
                failAll("BotGuard token generation timed out");
                throw new IOException("BotGuard token generation timed out");
            } catch (ExecutionException error) {
                Throwable cause = error.getCause();
                throw new IOException(cause != null && cause.getMessage() != null
                        ? cause.getMessage() : "BotGuard token generation failed");
            } finally {
                pending.remove(requestId);
            }
        }

        void onTokensResult(String requestId, String tokens) {
            CompletableFuture<String> future = pending.get(requestId);
            if (future != null) future.complete(tokens == null ? "" : tokens);
        }

        void onTokensError(String requestId, String error) {
            CompletableFuture<String> future = pending.get(requestId);
            if (future != null) future.completeExceptionally(
                    new IOException(error == null ? "BotGuard token generation failed" : error));
        }

        void failAll(String message) {
            Log.w(TAG, "event=PO_TOKEN_FAILURE error=" + message);
            CompletableFuture<Void> ready;
            WebView view;
            synchronized (stateLock) {
                dead = true;
                expiresAtMs = 0;
                generation++;
                ready = readyFuture;
                readyFuture = null;
                view = webView;
                webView = null;
                userAgent = null;
            }
            if (ready != null && !ready.isDone()) {
                ready.completeExceptionally(new IOException(message));
            }
            for (Map.Entry<String, CompletableFuture<String>> entry : pending.entrySet()) {
                entry.getValue().completeExceptionally(new IOException(message));
            }
            pending.clear();
            if (view != null) {
                Runnable destroy = () -> {
                    try {
                        view.destroy();
                    } catch (Exception ignored) {}
                };
                if (Looper.myLooper() == Looper.getMainLooper()) destroy.run();
                else main.post(destroy);
            }
        }

        void close() {
            failAll("closed");
        }

        private static ChallengeData parseChallenge(String body, String ua) throws Exception {
            JSONArray response = new JSONArray(body);
            JSONArray cdata = null;
            Object second = response.length() > 1 ? response.opt(1) : null;
            if (second instanceof String) {
                byte[] scrambled = Base64.decode((String) second, Base64.DEFAULT);
                for (int i = 0; i < scrambled.length; i++) {
                    scrambled[i] = (byte) ((scrambled[i] & 0xff) + 97);
                }
                cdata = new JSONArray(new String(scrambled, StandardCharsets.UTF_8));
            } else if (response.length() > 0 && response.opt(0) instanceof JSONArray) {
                cdata = response.getJSONArray(0);
            }
            if (cdata == null) throw new IOException("BotGuard challenge missing");
            if (cdata.length() < 6) throw new IOException("BotGuard challenge too short");
            String script = firstNonEmptyString(cdata.opt(1));
            if (script == null) {
                String interpreterUrl = firstNonEmptyString(cdata.opt(2));
                if (interpreterUrl == null) throw new IOException("BotGuard interpreter missing");
                script = getText(resolveInterpreterUrl(interpreterUrl), ua);
            }
            String program = cdata.optString(4, "");
            String globalName = cdata.optString(5, "");
            if (program.isEmpty() || globalName.isEmpty()) {
                throw new IOException("BotGuard program missing");
            }
            return new ChallengeData(script, program, globalName);
        }

        private static String firstNonEmptyString(Object value) {
            if (!(value instanceof JSONArray)) return null;
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) {
                Object item = array.opt(i);
                if (item instanceof String && !((String) item).isEmpty()) return (String) item;
            }
            return null;
        }

        private static URL resolveInterpreterUrl(String value) throws Exception {
            URL url;
            if (value.startsWith("//")) url = new URL("https:" + value);
            else if (value.startsWith("/")) url = new URL("https://www.youtube.com" + value);
            else if (value.startsWith("https://")) url = new URL(value);
            else if (value.startsWith("http://")) throw new IOException("insecure interpreter URL");
            else url = new URL("https:" + value);
            String host = url.getHost();
            String normalized = host.startsWith("www.") ? host.substring(4) : host;
            if (!"google.com".equals(normalized) && !"youtube.com".equals(normalized)) {
                throw new IOException("untrusted interpreter host: " + host);
            }
            return url;
        }

        private static String postJson(String url, String body, String ua) throws IOException {
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            try {
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setDoOutput(true);
                connection.setRequestProperty("User-Agent", ua);
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("Content-Type", CONTENT_TYPE);
                connection.setRequestProperty("x-goog-api-key", GOOG_API_KEY);
                connection.setRequestProperty("x-user-agent", "grpc-web-javascript/0.1");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(bytes);
                }
                int code = connection.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("BotGuard request failed with HTTP " + code);
                }
                return readLimited(connection.getInputStream(), MAX_BODY_BYTES);
            } finally {
                connection.disconnect();
            }
        }

        private static String getText(URL url, String ua) throws IOException {
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            try {
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setRequestProperty("User-Agent", ua);
                connection.setRequestProperty("Accept", "*/*");
                int code = connection.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("BotGuard interpreter request failed with HTTP " + code);
                }
                return readLimited(connection.getInputStream(), MAX_BODY_BYTES);
            } finally {
                connection.disconnect();
            }
        }

        private static String readLimited(InputStream input, int limit) throws IOException {
            try (InputStream source = input;
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int total = 0;
                int read;
                while ((read = source.read(buffer)) != -1) {
                    total += read;
                    if (total > limit) throw new IOException("BotGuard response too large");
                    output.write(buffer, 0, read);
                }
                return new String(output.toByteArray(), StandardCharsets.UTF_8);
            }
        }
    }
}
