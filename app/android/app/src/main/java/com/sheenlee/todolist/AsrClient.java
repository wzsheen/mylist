package com.sheenlee.todolist;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import android.util.Base64;

/**
 * 云端语音识别客户端。
 *
 * 从 SpeechBridge 里抽出来，App 内的录音链路和桌面小组件的前台服务共用同一份实现，
 * 避免两处签名逻辑走偏。密钥由用户在设置里填写，只在本地完成签名，不经过任何第三方服务器。
 */
final class AsrClient {

    static final int SAMPLE_RATE = 16000;
    static final long MAX_RECORD_MS = 55000L;

    private static final String TC_HOST = "asr.tencentcloudapi.com";
    private static final String TC_SERVICE = "asr";
    private static final String TC_ACTION = "SentenceRecognition";
    private static final String TC_VERSION = "2019-06-14";
    private static final String TC_REGION = "ap-shanghai";
    private static final String TC_CT = "application/json; charset=utf-8";

    private AsrClient() {
    }

    static String recognize(Context context, String provider, String key, String secret, String base64) throws Exception {
        if ("offline".equals(provider)) {
            return new OfflineSpeech(context).recognize(Base64.decode(base64, Base64.NO_WRAP));
        }
        if (key == null || key.trim().length() == 0) throw new Exception("缺少 AppKey/AppID");
        if (secret == null || secret.trim().length() == 0) throw new Exception("缺少 Secret/API Key");
        if (base64 == null || base64.length() == 0) throw new Exception("音频为空");

        if ("openai".equals(provider)) return openaiWhisper(secret.trim(), base64);
        if ("aliyun".equals(provider)) return aliyun(key.trim(), secret.trim(), base64);
        if ("tencent".equals(provider)) return tencent(key.trim(), secret.trim(), base64);
        if ("xunfei".equals(provider)) return xunfei(key.trim(), secret.trim(), base64);
        throw new Exception("未知服务商：" + provider);
    }

    /* --- OpenAI Whisper：只需 API Key，走 multipart/form-data --- */
    private static String openaiWhisper(String apiKey, String base64) throws Exception {
        byte[] wav = Base64.decode(base64, Base64.NO_WRAP);
        String boundary = "----sheenlee" + System.currentTimeMillis();
        URL url = new URL("https://api.openai.com/v1/audio/transcriptions");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writePart(body, boundary, "file", "speech.wav", "audio/wav", wav);
        writePart(body, boundary, "model", null, null, "whisper-1".getBytes(StandardCharsets.UTF_8));
        writePart(body, boundary, "language", null, null, "zh".getBytes(StandardCharsets.UTF_8));
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        conn.getOutputStream().write(body.toByteArray());
        int code = conn.getResponseCode();
        String resp = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        if (code >= 400) throw new Exception("Whisper HTTP " + code + ": " + resp);
        JSONObject j = new JSONObject(resp);
        return j.optString("text", "").trim();
    }

    private static String aliyun(String appKey, String accessKeySecret, String base64) throws Exception {
        throw new Exception("阿里云接入需完善 AccessToken 鉴权，请先用 Whisper 验证链路");
    }

    /**
     * 腾讯云一句话识别：用用户自己的 SecretId / SecretKey 在本地完成 TC3 签名，直连官方接口。
     */
    private static String tencent(String secretId, String secretKey, String base64) throws Exception {
        byte[] wav = Base64.decode(base64, Base64.NO_WRAP);
        if (wav.length > MAX_RECORD_MS * SAMPLE_RATE * 2L / 1000L + 44) {
            throw new Exception("录音超过 60 秒，请说短一点");
        }
        if (base64.length() > 3 * 1024 * 1024) {
            throw new Exception("音频超过 3MB，请说短一点");
        }

        JSONObject payload = new JSONObject();
        payload.put("EngSerViceType", "16k_zh");
        payload.put("SourceType", 1);
        payload.put("VoiceFormat", "wav");
        payload.put("Data", base64);
        payload.put("DataLen", wav.length);
        String body = payload.toString();

        long timestamp = System.currentTimeMillis() / 1000L;
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        String date = sdf.format(new Date(timestamp * 1000L));

        String canonicalHeaders = "content-type:" + TC_CT.toLowerCase(Locale.US) + "\n"
                + "host:" + TC_HOST + "\n";
        String signedHeaders = "content-type;host";
        String canonicalRequest = "POST\n/\n\n" + canonicalHeaders + "\n"
                + signedHeaders + "\n" + sha256Hex(body);

        String credentialScope = date + "/" + TC_SERVICE + "/tc3_request";
        String stringToSign = "TC3-HMAC-SHA256\n" + timestamp + "\n"
                + credentialScope + "\n" + sha256Hex(canonicalRequest);

        byte[] secretDate = hmacSha256(("TC3" + secretKey).getBytes(StandardCharsets.UTF_8), date);
        byte[] secretService = hmacSha256(secretDate, TC_SERVICE);
        byte[] secretSigning = hmacSha256(secretService, "tc3_request");
        String signature = toHex(hmacSha256(secretSigning, stringToSign));

        String authorization = "TC3-HMAC-SHA256 "
                + "Credential=" + secretId + "/" + credentialScope + ", "
                + "SignedHeaders=" + signedHeaders + ", "
                + "Signature=" + signature;

        URL url = new URL("https://" + TC_HOST + "/");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", TC_CT);
        conn.setRequestProperty("Host", TC_HOST);
        conn.setRequestProperty("Authorization", authorization);
        conn.setRequestProperty("X-TC-Action", TC_ACTION);
        conn.setRequestProperty("X-TC-Version", TC_VERSION);
        conn.setRequestProperty("X-TC-Timestamp", String.valueOf(timestamp));
        conn.setRequestProperty("X-TC-Region", TC_REGION);

        OutputStream os = conn.getOutputStream();
        os.write(body.getBytes(StandardCharsets.UTF_8));
        os.flush();
        os.close();

        int code = conn.getResponseCode();
        String resp = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();

        JSONObject root = new JSONObject(resp);
        JSONObject r = root.optJSONObject("Response");
        if (r == null) throw new Exception("腾讯云返回格式异常：" + brief(resp));
        if (r.has("Error")) {
            JSONObject err = r.optJSONObject("Error");
            String errCode = err == null ? "" : err.optString("Code", "");
            String errMsg = err == null ? "" : err.optString("Message", "");
            throw new Exception(translateTcError(errCode, errMsg));
        }
        if (code >= 400) throw new Exception("腾讯云 HTTP " + code + "：" + brief(resp));
        return r.optString("Result", "").trim();
    }

    private static String translateTcError(String code, String raw) {
        if (code.contains("SignatureExpire"))
            return "签名过期：手机时间与标准时间相差超过 5 分钟，请把系统时间设为自动同步";
        if (code.contains("SecretIdNotFound") || code.contains("InvalidSecretId"))
            return "SecretId 不存在或已被禁用，请在「设置 → 语音识别」里重新粘贴 SecretId";
        if (code.contains("SignatureFailure") || code.contains("TokenFailure"))
            return "SecretKey 不正确，请检查是否复制完整、有没有多余空格";
        if (code.contains("UserNotRegistered"))
            return "还没有开通腾讯云「语音识别 ASR」服务，请先到腾讯云控制台开通";
        if (code.contains("UserHasNoAmount") || code.contains("UserHasNoFreeAmount")
                || code.contains("ServiceIsolate"))
            return "账户欠费或免费额度已用完，请到腾讯云控制台充值 / 购买资源包";
        if (code.contains("ErrorVoicedataTooLong") || code.contains("ErrorContentlength"))
            return "录音太长，请说短一点（60 秒以内）";
        if (code.contains("ErrorInvalidVoicedata") || code.contains("ErrorInvalidVoiceFormat"))
            return "音频格式不被接受，请重试录音";
        return "腾讯云返回错误 " + code + (raw == null ? "" : "：" + brief(raw));
    }

    private static String brief(String s) {
        if (s == null) return "";
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    private static String sha256Hex(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return toHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] hmacSha256(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            String h = Integer.toHexString(x & 0xFF);
            if (h.length() == 1) sb.append('0');
            sb.append(h);
        }
        return sb.toString();
    }

    private static String xunfei(String appId, String apiSecret, String base64) throws Exception {
        throw new Exception("讯飞接入需 WebSocket，请先用 Whisper 验证链路");
    }

    private static void writePart(ByteArrayOutputStream body, String boundary, String name, String filename, String contentType, byte[] data) throws Exception {
        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        String cd = "Content-Disposition: form-data; name=\"" + name + "\"";
        if (filename != null) cd += "; filename=\"" + filename + "\"";
        body.write((cd + "\r\n").getBytes(StandardCharsets.UTF_8));
        if (contentType != null) {
            body.write(("Content-Type: " + contentType + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        body.write("\r\n".getBytes(StandardCharsets.UTF_8));
        body.write(data);
        body.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private static String readStream(InputStream in) throws Exception {
        if (in == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        return sb.toString();
    }

    /* WAV 打包：16kHz / 16bit / 单声道 */
    static byte[] pcmToWav(byte[] pcm, int sampleRate, int channels, int bitsPerSample) {
        int dataLen = pcm.length;
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int blockAlign = channels * bitsPerSample / 8;
        ByteArrayOutputStream out = new ByteArrayOutputStream(dataLen + 44);
        try {
            out.write("RIFF".getBytes(StandardCharsets.US_ASCII));
            writeIntLE(out, 36 + dataLen);
            out.write("WAVE".getBytes(StandardCharsets.US_ASCII));
            out.write("fmt ".getBytes(StandardCharsets.US_ASCII));
            writeIntLE(out, 16);
            writeShortLE(out, (short) 1);
            writeShortLE(out, (short) channels);
            writeIntLE(out, sampleRate);
            writeIntLE(out, byteRate);
            writeShortLE(out, (short) blockAlign);
            writeShortLE(out, (short) bitsPerSample);
            out.write("data".getBytes(StandardCharsets.US_ASCII));
            writeIntLE(out, dataLen);
            out.write(pcm);
        } catch (Exception ignored) {
        }
        return out.toByteArray();
    }

    private static void writeIntLE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }

    private static void writeShortLE(ByteArrayOutputStream out, short v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }
}
