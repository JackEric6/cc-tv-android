package com.github.tvbox.osc.server;

import android.os.Build;
import android.provider.Settings;

import com.github.catvod.net.OkHttp;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.KV;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import okhttp3.FormBody;
import okhttp3.Request;
import okhttp3.Response;

/** 瓜子影视业务接口客户端，负责 token 生命周期和四段请求链路。 */
final class GuaziApi {
    private static final String TOKEN_KEY = "guazi_api_token";
    private static final String DEVICE_KEY = "guazi_device_key";
    private static final long REQUEST_TIMEOUT_MS = 25_000L;
    private static final int PLAY_NETWORK_RETRIES = 1;
    /** 首页一次慢栏目不能拖住整屏；播放、搜索等链路仍沿用常规超时。 */
    private static final long HOME_REQUEST_TIMEOUT_MS = 10_000L;
    private static final long HOME_TOKEN_TIMEOUT_MS = 15_000L;
    private static final Object TOKEN_LOCK = new Object();
    /** 注册请求可能卡在系统 DNS；隔离到守护线程，首页调用方只限时等待共享结果。 */
    private static final ExecutorService TOKEN_EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "guazi-token-register");
        thread.setDaemon(true);
        return thread;
    });
    private static CompletableFuture<String> tokenRegistration;
    private static final GuaziApi INSTANCE = new GuaziApi();

    private GuaziApi() {
    }

    static GuaziApi get() {
        return INSTANCE;
    }

    JsonObject search(String keyword) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("keywords", keyword);
        params.addProperty("order_val", "0");
        params.addProperty("search_type", "");
        return request("/App/Index/findMoreVod", params);
    }

    JsonArray homeNavigation() throws IOException {
        JsonElement value = requestValue(
                "/App/Index/indexPid", new JsonObject(), HOME_REQUEST_TIMEOUT_MS, HOME_TOKEN_TIMEOUT_MS);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : new JsonArray();
    }

    JsonObject homePage(String pid) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("pid", pid);
        return request("/App/IndexList/index", params, HOME_REQUEST_TIMEOUT_MS, HOME_TOKEN_TIMEOUT_MS);
    }

    JsonObject homePlaylist(String showId, String pid) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("show_id", showId);
        params.addProperty("pid", pid);
        return request("/App/IndexList/hotsList", params, HOME_REQUEST_TIMEOUT_MS, HOME_TOKEN_TIMEOUT_MS);
    }

    JsonObject category(String tid, int page, Map<String, String> filters) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("area", value(filters, "area", "0"));
        params.addProperty("sub", value(filters, "sub", categorySub(tid)));
        params.addProperty("year", value(filters, "year", "0"));
        params.addProperty("pageSize", "30");
        params.addProperty("sort", value(filters, "sort", "d_id"));
        params.addProperty("page", String.valueOf(Math.max(1, page)));
        params.addProperty("tid", tid);
        return request("/App/IndexList/indexList", params, HOME_REQUEST_TIMEOUT_MS, HOME_TOKEN_TIMEOUT_MS);
    }

    JsonObject playInfo(String vodId) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("token_id", "");
        params.addProperty("vod_id", vodId);
        params.addProperty("mobile_time", String.valueOf(System.currentTimeMillis() / 1000L));
        params.addProperty("token", KV.get(TOKEN_KEY, ""));
        return request("/App/IndexPlay/playInfo", params);
    }

    JsonObject detail(String vodId) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("d_id", vodId);
        return request("/App/Resource/Vod/showOne", params);
    }

    JsonObject episodes(String cloudId, String vodId) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("vurl_cloud_id", cloudId);
        params.addProperty("vod_d_id", vodId);
        return request("/App/Resource/Vurl/show", params);
    }

    String play(String vodId, String cloudId, String domainType, String vurlId,
                String resolution, String type) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("vod_id", vodId);
        params.addProperty("vurl_cloud_id", cloudId);
        params.addProperty("domain_type", domainType);
        params.addProperty("vurl_id", vurlId);
        params.addProperty("resolution", resolution);
        params.addProperty("type", type);
        JsonObject result = playRequest(params);
        String url = findPlayableUrl(result);
        if (url.isEmpty()) throw new IOException("瓜子播放接口没有返回媒体地址");
        return url;
    }

    /** 播放地址接口会偶发读超时；只重试一次可恢复瞬时网络波动，不重试业务错误或鉴权错误。 */
    private JsonObject playRequest(JsonObject params) throws IOException {
        IOException previousFailure = null;
        for (int attempt = 0; attempt <= PLAY_NETWORK_RETRIES; attempt++) {
            try {
                return request("/App/Resource/VurlDetail/showOne", params);
            } catch (IOException exception) {
                if (attempt >= PLAY_NETWORK_RETRIES || !isTransientNetworkFailure(exception)) {
                    if (previousFailure != null) exception.addSuppressed(previousFailure);
                    throw exception;
                }
                previousFailure = exception;
            }
        }
        throw new IOException("瓜子播放接口请求失败", previousFailure);
    }

    private static boolean isTransientNetworkFailure(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof SocketTimeoutException
                    || current instanceof ConnectException
                    || current instanceof UnknownHostException
                    || current instanceof InterruptedIOException) {
                return true;
            }
        }
        return false;
    }

    private JsonObject request(String path, JsonObject params) throws IOException {
        return request(path, params, REQUEST_TIMEOUT_MS, REQUEST_TIMEOUT_MS);
    }

    private JsonObject request(String path, JsonObject params, long timeoutMs, long tokenTimeoutMs)
            throws IOException {
        JsonElement value = requestValue(path, params, timeoutMs, tokenTimeoutMs);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }

    private JsonElement requestValue(String path, JsonObject params) throws IOException {
        return requestValue(path, params, REQUEST_TIMEOUT_MS, REQUEST_TIMEOUT_MS);
    }

    private JsonElement requestValue(String path, JsonObject params, long timeoutMs, long tokenTimeoutMs)
            throws IOException {
        String token = awaitToken(tokenTimeoutMs);
        try {
            return doRequestValue(path, params, token, timeoutMs);
        } catch (GuaziAuthException authException) {
            synchronized (TOKEN_LOCK) {
                String current = KV.get(TOKEN_KEY, "");
                if (current.isEmpty() || current.equals(token)) {
                    KV.put(TOKEN_KEY, "");
                }
            }
            return doRequestValue(path, params, awaitToken(tokenTimeoutMs), timeoutMs);
        }
    }

    private String awaitToken(long timeoutMs) throws IOException {
        String token = KV.get(TOKEN_KEY, "");
        if (!token.isEmpty()) return token;

        CompletableFuture<String> future;
        boolean startRegistration = false;
        synchronized (TOKEN_LOCK) {
            token = KV.get(TOKEN_KEY, "");
            if (!token.isEmpty()) return token;
            future = tokenRegistration;
            if (future == null) {
                future = new CompletableFuture<>();
                tokenRegistration = future;
                startRegistration = true;
            }
        }

        if (startRegistration) {
            final CompletableFuture<String> registration = future;
            final long registrationTimeoutMs = timeoutMs;
            TOKEN_EXECUTOR.execute(() -> {
                try {
                    registration.complete(registerLocked(registrationTimeoutMs));
                } catch (Throwable throwable) {
                    registration.completeExceptionally(throwable);
                } finally {
                    synchronized (TOKEN_LOCK) {
                        if (tokenRegistration == registration) tokenRegistration = null;
                    }
                }
            });
        }

        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            throw new IOException("瓜子设备注册等待超时", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("瓜子设备注册等待被中断", exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException("瓜子设备注册失败", cause == null ? exception : cause);
        }
    }

    private String registerLocked() throws IOException {
        return registerLocked(REQUEST_TIMEOUT_MS);
    }

    private String registerLocked(long timeoutMs) throws IOException {
        String oldKey = stableDeviceKey();
        String deviceKey = KV.get(DEVICE_KEY, "");
        if (deviceKey.isEmpty()) deviceKey = newDeviceKey();
        for (int attempt = 0; attempt < 2; attempt++) {
            JsonObject params = new JsonObject();
            params.addProperty("old_key", oldKey);
            params.addProperty("new_key", deviceKey);
            params.addProperty("phone_type", "1");
            params.addProperty("code", "");
            try {
                JsonObject result = doRequest("/App/Authentication/Device/signUp", params, "", timeoutMs);
                String token = string(result, "token");
                if (!token.isEmpty()) {
                    KV.put(DEVICE_KEY, deviceKey);
                    KV.put(TOKEN_KEY, token);
                    return token;
                }
            } catch (GuaziAuthException ignored) {
                // 设备号已注册时换一个 new_key 再注册，避免把错误 token 留在本地。
            }
            deviceKey = newDeviceKey();
        }
        throw new IOException("瓜子设备注册失败");
    }

    private JsonObject doRequest(String path, JsonObject params, String token) throws IOException {
        return doRequest(path, params, token, REQUEST_TIMEOUT_MS);
    }

    private JsonObject doRequest(String path, JsonObject params, String token, long timeoutMs) throws IOException {
        JsonElement value = doRequestValue(path, params, token, timeoutMs);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }

    private JsonElement doRequestValue(String path, JsonObject params, String token) throws IOException {
        return doRequestValue(path, params, token, REQUEST_TIMEOUT_MS);
    }

    private JsonElement doRequestValue(String path, JsonObject params, String token, long timeoutMs)
            throws IOException {
        try {
            long time = System.currentTimeMillis() / 1000L;
            Map<String, String> values = GuaziCrypto.createForm(params, token, time);
            FormBody.Builder body = new FormBody.Builder();
            for (Map.Entry<String, String> entry : values.entrySet()) body.add(entry.getKey(), entry.getValue());
            Request request = new Request.Builder()
                    .url(GuaziCrypto.BASE_URL + path)
                    .header("api-ver", GuaziCrypto.API_VERSION)
                    .header("code", "GZ0007")
                    .header("lang", "zh_cn")
                    .header("PackageName", GuaziCrypto.PACKAGE_NAME)
                    .header("Ver", GuaziCrypto.API_VERSION)
                    .header("Version", GuaziCrypto.VERSION_CODE)
                    .header("Referer", GuaziCrypto.BASE_URL)
                    .post(body.build())
                    .build();
            try (Response response = OkHttp.client(timeoutMs).newBuilder()
                    .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .build()
                    .newCall(request)
                    .execute()) {
                if (response.body() == null) throw new IOException("瓜子接口响应为空");
                String raw = response.body().string();
                int code = GuaziCrypto.responseCode(raw);
                if (code != 200) {
                    if (code == 401 || code == 403 || GuaziCrypto.responseMessage(raw).contains("token")) {
                        throw new GuaziAuthException(GuaziCrypto.responseMessage(raw));
                    }
                    throw new IOException("瓜子接口错误: " + GuaziCrypto.responseMessage(raw));
                }
                return GuaziCrypto.decodeResponseValue(raw);
            }
        } catch (GuaziAuthException exception) {
            throw exception;
        } catch (Throwable throwable) {
            throw new IOException("瓜子接口请求失败: " + throwable.getMessage(), throwable);
        }
    }

    private String stableDeviceKey() {
        try {
            String androidId = Settings.Secure.getString(
                    App.getInstance().getContentResolver(), Settings.Secure.ANDROID_ID);
            if (androidId != null && !androidId.trim().isEmpty()) return "android-" + androidId.trim();
        } catch (Throwable ignored) {
        }
        return "android-" + Build.MANUFACTURER + "-" + Build.MODEL;
    }

    private String newDeviceKey() {
        return "cc-tv-" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String string(JsonObject object, String key) {
        try {
            return object != null && object.has(key) && !object.get(key).isJsonNull()
                    ? object.get(key).getAsString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String value(Map<String, String> values, String key, String fallback) {
        String value = values == null ? "" : values.get(key);
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private static String categorySub(String tid) {
        if ("1".equals(tid)) return "5";
        if ("2".equals(tid)) return "12";
        if ("3".equals(tid)) return "22";
        if ("4".equals(tid)) return "30";
        return "";
    }

    private static String findPlayableUrl(JsonElement element) {
        if (element == null || element.isJsonNull()) return "";
        if (element.isJsonPrimitive()) {
            String value = element.getAsString().trim();
            String lower = value.toLowerCase(java.util.Locale.ROOT);
            return value.startsWith("http") && (lower.contains(".m3u8") || lower.contains(".mp4")
                    || lower.contains(".mpd")) ? value : "";
        }
        if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) {
                String value = findPlayableUrl(child);
                if (!value.isEmpty()) return value;
            }
            return "";
        }
        JsonObject object = element.getAsJsonObject();
        String[] priority = {"url", "play_url", "playUrl", "m3u8", "video_url", "videoUrl", "data", "result"};
        for (String key : priority) {
            if (object.has(key)) {
                String value = findPlayableUrl(object.get(key));
                if (!value.isEmpty()) return value;
            }
        }
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            String value = findPlayableUrl(entry.getValue());
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    private static final class GuaziAuthException extends IOException {
        GuaziAuthException(String message) {
            super(message);
        }
    }
}
