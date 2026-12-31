package ai.agent1c.hitomi;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class HitomiCloudChatClient {
    private static final String MODEL = "grok-4-latest";
    private static final String DIRECT_MODEL = "grok-4";
    private static final String DIRECT_XAI_CHAT_URL = "https://api.x.ai/v1/chat/completions";
    private static final double TEMPERATURE = 0.4;
    private static final String OLLAMA_TAGS_PATH = "/api/tags";
    private static final String OLLAMA_CHAT_PATH = "/api/chat";

    private final Context appContext;
    private final HitomiAuthManager authManager;
    private final SolanaWalletClient solanaWalletClient;
    private final String soulTemplate;
    private final String toolsText;

    public HitomiCloudChatClient(Context context) {
        this.appContext = context.getApplicationContext();
        this.authManager = new HitomiAuthManager(appContext);
        this.solanaWalletClient = new SolanaWalletClient(appContext);
        this.soulTemplate = readRawText(appContext, R.raw.soul_md);
        this.toolsText = readRawText(appContext, R.raw.tools_md);
    }

    public String send(JSONArray historyMessages, String userName) throws Exception {
        String systemPrompt = buildSystemPrompt(userName);
        JSONArray payloadMessages = new JSONArray();
        payloadMessages.put(new JSONObject().put("role", "system").put("content", systemPrompt));
        for (int i = 0; i < historyMessages.length(); i++) {
            payloadMessages.put(historyMessages.getJSONObject(i));
        }

        JSONObject body = new JSONObject();
        body.put("model", BuildConfig.IS_OPEN_VARIANT ? DIRECT_MODEL : MODEL);
        body.put("temperature", TEMPERATURE);
        body.put("messages", payloadMessages);

        if (BuildConfig.IS_OPEN_VARIANT) {
            String endpoint = authManager.getLocalEndpoint();
            if (!endpoint.isEmpty()) {
                return sendDirectOllama(payloadMessages, endpoint);
            }
            String apiKey = authManager.getDirectApiKey();
            if (apiKey.isEmpty()) {
                throw new IllegalStateException("Please enter an Ollama endpoint or xAI API key first.");
            }
            return sendDirectXai(body, apiKey, userName);
        }

        if (authManager.isDemoMode()) {
            return buildReviewerDemoReply(historyMessages, userName);
        }

        String accessToken = authManager.ensureValidAccessToken();
        if (accessToken == null || accessToken.isEmpty()) {
            throw new IllegalStateException("Please sign in first.");
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(HitomiAuthManager.CHAT_ENDPOINT_URL).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("apikey", HitomiAuthManager.BACKEND_PUBLIC_KEY);
        conn.setRequestProperty("Authorization", "Bearer " + accessToken);
        conn.setDoOutput(true);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }

        int code = conn.getResponseCode();
        String respText = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        JSONObject resp = respText.isEmpty() ? new JSONObject() : new JSONObject(respText);
        if (code < 200 || code >= 300) {
            String errMsg = "";
            JSONObject err = resp.optJSONObject("error");
            if (err != null) {
                String ecode = err.optString("code", "");
                String emsg = err.optString("message", "");
                errMsg = (ecode.isEmpty() ? "" : " code=" + ecode) + (emsg.isEmpty() ? "" : ": " + emsg);
            }
            if (code == 429) {
                return "I ran out of tokens, " + (userName == null || userName.isEmpty() ? "friend" : userName) + ". :(🐷 Let's talk again tomorrow. :)🦔";
            }
            throw new IllegalStateException("Cloud provider call failed (" + code + ")" + errMsg);
        }
        JSONArray choices = resp.optJSONArray("choices");
        if (choices == null || choices.length() == 0) throw new IllegalStateException("Cloud provider returned no message.");
        JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
        String content = msg != null ? msg.optString("content", "") : "";
        if (content == null || content.trim().isEmpty()) throw new IllegalStateException("Cloud provider returned no message.");
        return content.trim();
    }

    private String sendDirectXai(JSONObject body, String apiKey, String userName) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(DIRECT_XAI_CHAT_URL).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setDoOutput(true);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }

        int code = conn.getResponseCode();
        String respText = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        JSONObject resp = respText.isEmpty() ? new JSONObject() : new JSONObject(respText);
        if (code < 200 || code >= 300) {
            String errMsg = "";
            JSONObject err = resp.optJSONObject("error");
            if (err != null) {
                String ecode = err.optString("code", "");
                String emsg = err.optString("message", "");
                errMsg = (ecode.isEmpty() ? "" : " code=" + ecode) + (emsg.isEmpty() ? "" : ": " + emsg);
            }
            if (code == 401) {
                throw new IllegalStateException("Grok API key rejected" + errMsg);
            }
            if (code == 429) {
                return "I ran out of tokens, " + (userName == null || userName.isEmpty() ? "friend" : userName) + ". :(🐷 Let's talk again tomorrow. :)🦔";
            }
            throw new IllegalStateException("Grok API call failed (" + code + ")" + errMsg);
        }
        JSONArray choices = resp.optJSONArray("choices");
        if (choices == null || choices.length() == 0) throw new IllegalStateException("Grok returned no message.");
        JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
        String content = msg != null ? msg.optString("content", "") : "";
        if (content == null || content.trim().isEmpty()) throw new IllegalStateException("Grok returned no message.");
        return content.trim();
    }

    private String sendDirectOllama(JSONArray payloadMessages, String endpoint) throws Exception {
        String model = fetchOllamaModel(endpoint);
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("stream", false);
        body.put("messages", payloadMessages);
        body.put("options", new JSONObject().put("temperature", TEMPERATURE));

        HttpURLConnection conn = (HttpURLConnection) new URL(buildOllamaUrl(endpoint)).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }

        int code = conn.getResponseCode();
        String respText = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        JSONObject resp = respText.isEmpty() ? new JSONObject() : new JSONObject(respText);
        if (code < 200 || code >= 300) {
            String errMsg = resp.optString("error", "");
            if (errMsg.isEmpty()) errMsg = resp.optString("message", "");
            if (errMsg.isEmpty()) errMsg = "unknown error";
            throw new IllegalStateException("Ollama call failed (" + code + "): " + errMsg);
        }
        JSONObject msg = resp.optJSONObject("message");
        String content = msg != null ? msg.optString("content", "") : "";
        if (content == null || content.trim().isEmpty()) {
            throw new IllegalStateException("Ollama returned no message.");
        }
        return content.trim();
    }

    private String fetchOllamaModel(String endpoint) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(buildOllamaTagsUrl(endpoint)).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        int code = conn.getResponseCode();
        String respText = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        JSONObject resp = respText.isEmpty() ? new JSONObject() : new JSONObject(respText);
        if (code < 200 || code >= 300) {
            String errMsg = resp.optString("error", "");
            if (errMsg.isEmpty()) errMsg = resp.optString("message", "");
            throw new IllegalStateException("Could not query Ollama models (" + code + ")" + (errMsg.isEmpty() ? "" : ": " + errMsg));
        }
        JSONArray models = resp.optJSONArray("models");
        if (models == null || models.length() == 0) {
            throw new IllegalStateException("No Ollama models found. Pull one first, for example `ollama pull qwen2.5:3b`.");
        }
        JSONObject first = models.optJSONObject(0);
        String model = first == null ? "" : first.optString("model", "").trim();
        if (model.isEmpty()) {
            model = first == null ? "" : first.optString("name", "").trim();
        }
        if (model.isEmpty()) {
            throw new IllegalStateException("Ollama returned models, but none had a usable name.");
        }
        return model;
    }

    private static String buildOllamaUrl(String endpoint) {
        if (endpoint.endsWith("/api/chat")) return endpoint;
        return endpoint + OLLAMA_CHAT_PATH;
    }

    private static String buildOllamaTagsUrl(String endpoint) {
        if (endpoint.endsWith("/api/chat")) {
            return endpoint.substring(0, endpoint.length() - "/api/chat".length()) + OLLAMA_TAGS_PATH;
        }
        return endpoint + OLLAMA_TAGS_PATH;
    }

    private String buildReviewerDemoReply(JSONArray historyMessages, String userName) {
        String lastUser = "";
        if (historyMessages != null) {
            for (int i = historyMessages.length() - 1; i >= 0; i--) {
                JSONObject msg = historyMessages.optJSONObject(i);
                if (msg != null && "user".equals(msg.optString("role", ""))) {
                    lastUser = msg.optString("content", "").trim();
                    break;
                }
            }
        }
        String lower = lastUser.toLowerCase();
        if (lower.contains("open ") || lower.contains("browse") || lower.contains("website") || lower.contains("http://") || lower.contains("https://")) {
            String url = extractDemoUrl(lastUser);
            return "Opening the Hitomi Browser in Reviewer Demo Mode! {{tool:android_browser_open|url=" + url + "}}";
        }
        if (lower.isEmpty() || lower.startsWith("hi") || lower.startsWith("hello") || lower.startsWith("hey") || lower.contains("who are you")) {
            return "Hi fren! I\'m Hitomi from Hedgey Hog Town, running in Reviewer Demo Mode so you can try my floating overlay, chat bubble, voice controls, and mini browser without signing in to X.";
        }
        if (lower.contains("help") || lower.contains("what can you do") || lower.contains("feature") || lower.contains("demo")) {
            return "In Reviewer Demo Mode you can drag my floating hedgehog, chat here, say \"open example.com\" to preview the floating mini browser, or test the mic, Solana, and Termux windows.";
        }
        String snippet = lastUser.length() > 80 ? lastUser.substring(0, 80) + "..." : lastUser;
        return "Demo reply from Hitomi: I heard \"" + snippet + "\"! Local overlay features work without X sign-in—try saying \"open example.com\" to test my floating mini browser.";
    }

    private static String extractDemoUrl(String text) {
        if (text != null) {
            String[] tokens = text.split("\\s+");
            for (String raw : tokens) {
                String cleaned = raw.replaceAll("^[(\"\']+|[.,!?)\"\']+$", "");
                if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
                    return cleaned;
                }
                if (cleaned.contains(".") && !cleaned.startsWith(".") && !cleaned.endsWith(".") && cleaned.length() >= 4) {
                    return "https://" + cleaned;
                }
            }
        }
        return "https://example.com";
    }

    private String buildSystemPrompt(String userName) {
        String safeName = (userName == null || userName.trim().isEmpty()) ? "friend" : userName.trim();
        StringBuilder prompt = new StringBuilder();
        prompt.append(soulTemplate.replace("{user_name}", safeName))
            .append("\n\n")
            .append(toolsText);
        SolanaWalletClient.StoredWallet storedWallet = solanaWalletClient.getStoredWallet();
        String walletAddress = storedWallet == null ? "" : storedWallet.address;
        if (walletAddress != null && !walletAddress.trim().isEmpty()) {
            prompt.append("\n\n")
                .append("Runtime note: the user is connected with Solana wallet \"")
                .append(walletAddress.trim())
                .append("\". You may inspect balance and recent transactions when needed.");
        }
        return prompt.toString();
    }

    private static String readRawText(Context context, int resId) {
        try (InputStream is = context.getResources().openRawResource(resId);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            boolean first = true;
            while ((line = br.readLine()) != null) {
                if (!first) sb.append('\n');
                sb.append(line);
                first = false;
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String readAll(InputStream stream) throws Exception {
        if (stream == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }
}
