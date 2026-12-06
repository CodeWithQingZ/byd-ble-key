package com.qinl.car.pub.sign;


import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 用手表扫码授权调 APP 域签到接口。
 *
 * 输入只有 5 个：encryToken / signToken / identifier / identifierType / vin(+brand)。
 * 其余字段按固定模板填，不需要从本地配置里拼装。
 *
 * 积分余额与签到共用同一套信封，只是路径换成
 * /club/sea/cRights/integral/user/user（原 App 口径），
 * 返回里的 available_integral_sum 就是可用积分。
 */
public final class SignIn {

    public static final String BASE_CN = "https://dilinksuperappserver-cn.byd.auto";
    private static final String SIGN_PATH = "/club/sea/commonUc/activity/sign/signIn";
    private static final String POINTS_PATH = "/club/sea/cRights/integral/user/user";

    public static final class Cred {
        public String encryToken;
        public String signToken;
        public String identifier;
        public String identifierType = "0";
        public String vin;
        public String vehicleBrand = "dynasty";
        public String appChannel = "99";
        public String appVersion = "531";
        public String deviceName = "ANDROID";
        /**
         * 设备指纹 = md5(登录账号)。必须与登录请求**完全相同**，否则云端会把签到当成
         * 另一台陌生设备：回 code=22，并在 message 里附一条「您的账号在 XXX 上通过密码登录」。
         * 空串时回退 md5(identifier)（扫码会话那条老路）。
         */
        public String imeiMd5 = "";
        public String sdk = "35";
        public String networkType = "wifi";
        /** 外层信封字段，必须与登录外层同值（登录用的是 d.imei / d.ostype / d.mac）。 */
        public String imei = "BANGCLE01234";
        public String ostype = "and";
        public String mac = "00:00:00:00:00:00";
        public String mobileBrand = "XIAOMI";
        public String mobileModel = "23127PN0CC";
        public String networkOperator = "无";
        public String osVersion = "34";
        public String model = "23127PN0CC";
        public String manufacturer = "Xiaomi";
    }

    public static final class Result {
        public boolean ok;
        public String code;
        public String message;
        public boolean duplicate;
        public int durationDays = -1;
        public int integral;
        public JSONObject data;
    }

    /** 积分余额。available / gained 为 -1 表示没取到。 */
    public static final class Points {
        public boolean ok;
        public long available = -1;
        public long gained = -1;
        public String phone = "";
        public String nickname = "";
        public String code;
        public String message = "";
    }

    /** 协议层/业务层失败。code 为 E_SESSION 时表示要重新扫码授权。 */
    public static final class ApiException extends Exception {
        public final String code;

        ApiException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private SignIn() {
    }

    public static Result run(Cred cred, InputStream vaultRes) throws Exception {
        return run(cred, vaultRes, BASE_CN);
    }

    public static Result run(Cred cred, InputStream vaultRes, String base) throws Exception {
        Sealer sealer = new Sealer(Vault.load(vaultRes));
        Result r = new Result();
        JSONObject data;
        try {
            data = call(base, SIGN_PATH, cred, sealer);
        } catch (ApiException e) {
            r.code = e.code;
            r.message = e.getMessage();
            return r;
        }
        r.ok = true;
        r.code = "200";
        r.data = data;
        r.duplicate = data.optBoolean("duplicate", false);
        r.durationDays = data.optInt("durationDays", -1);
        r.integral = data.optInt("integral", 0);
        return r;
    }

    /** 查积分余额（不签到）。 */
    public static Points points(Cred cred, InputStream vaultRes) throws Exception {
        return points(cred, vaultRes, BASE_CN);
    }

    public static Points points(Cred cred, InputStream vaultRes, String base) throws Exception {
        Points p = new Points();
        if (cred.vin == null || cred.vin.trim().isEmpty()) {
            p.code = "E_VIN";
            p.message = "缺少 VIN，无法查询积分";
            return p;
        }
        Sealer sealer = new Sealer(Vault.load(vaultRes));
        try {
            JSONObject data = call(base, POINTS_PATH, cred, sealer);
            long a = data.optLong("available_integral_sum", -1L);
            if (a < 0) {
                p.code = "E_NODATA";
                p.message = "响应缺少 available_integral_sum";
                return p;
            }
            p.ok = true;
            p.code = "200";
            p.available = a;
            p.gained = data.optLong("gain_integral_sum", -1L);
            p.phone = data.optString("phone_no", "");
            p.nickname = data.optString("nick_name", "");
        } catch (ApiException e) {
            p.code = e.code;
            p.message = e.getMessage();
        }
        return p;
    }

    /**
     * 发一次请求并解到 data 层。
     * 失败抛 ApiException（信封/会话/业务），网络异常原样抛。
     */
    private static JSONObject call(String base, String path, Cred cred, Sealer sealer) throws Exception {
        String body = buildRequest(cred, sealer);
        String raw = post(base + path, body, cred);
        String trimmed = raw == null ? "" : raw.trim();
        if (!trimmed.startsWith("{")) {
            // 签名/凭据被网关拒绝时会回 HTML（Spring Whitelabel），直接说清楚
            String head = trimmed.length() > 60 ? trimmed.substring(0, 60) : trimmed;
            StringBuilder flat = new StringBuilder(head.length());
            for (int i = 0; i < head.length(); i++) {
                char ch = head.charAt(i);
                flat.append(ch == 10 || ch == 13 ? ' ' : ch);
            }
            throw new ApiException("E_NOTJSON", "服务端返回非 JSON（凭据失效或被网关拒绝）：" + flat);
        }
        String env = new JSONObject(trimmed).optString("response");
        if (env.isEmpty()) {
            throw new ApiException("E_ENVELOPE", "响应缺少 response 信封");
        }
        JSONObject head;
        try {
            head = new JSONObject(sealer.open(env));
        } catch (Throwable t) {
            throw new ApiException("E_SEAL", "响应解封失败：" + t.getMessage());
        }
        String code = head.optString("code", "?");
        String headMsg = head.optString("message", "");
        if ("22".equals(code) || "224".equals(code)) {
            // ★ 3.26.134：这条链路现在用的是**账户登录**的令牌（不是扫码会话），
            //   再让用户「重新扫码授权」是错的（扫码服务器本来就是坏的），改为登录账户。
            // ★ 3.26.137：把服务端原话一并带出 —— 22 到底是「会话失效」还是
            //   「identifier 与该会话不匹配」，只有服务器那句话能区分。
            throw new ApiException("E_SESSION", "签到会话被拒（code=" + code +
                    (headMsg.isEmpty() ? "" : "，服务端：" + headMsg) + "）");
        }
        if (!"200".equals(code)) {
            throw new ApiException("E_HTTP_" + code, "code=" + code + " " + head.optString("message", ""));
        }
        String respondData = head.optString("respondData");
        if (respondData.isEmpty()) {
            throw new ApiException("E_NODATA", "响应缺少 respondData");
        }
        JSONObject biz = new JSONObject(Codec.decrypt(respondData, Codec.md5(cred.encryToken)));
        int ret = biz.optInt("ret", -1);
        if (ret != 200) {
            throw new ApiException("E_BIZ_" + ret, "ret=" + ret + " " + biz.optString("msg", ""));
        }
        JSONObject data = biz.optJSONObject("data");
        return data == null ? new JSONObject() : data;
    }

    /** 只做协议构造，不发网络，便于离线自测。 */
    public static String buildRequest(Cred cred, Sealer sealer) throws Exception {
        String encKey = Codec.md5(cred.encryToken);
        String signKey = Codec.md5(cred.signToken);
        String imeiMd5 = (cred.imeiMd5 == null || cred.imeiMd5.trim().isEmpty())
                ? Codec.md5(cred.identifier) : cred.imeiMd5.trim();
        String ts = String.valueOf(System.currentTimeMillis());

        JSONObject inner = new JSONObject();
        inner.put("vin", cred.vin);
        inner.put("super_uid", cred.identifier);
        inner.put("scene", "my_page");
        inner.put("deviceName", cred.deviceName);
        inner.put("deviceType", "0");
        inner.put("imeiMD5", imeiMd5);
        inner.put("mobileBrand", cred.mobileBrand);
        inner.put("mobileModel", cred.mobileModel);
        inner.put("networkOperator", cred.networkOperator);
        inner.put("networkType", cred.networkType);
        inner.put("osType", "Android");
        inner.put("osVersion", cred.osVersion);
        inner.put("random", Codec.nonce());
        inner.put("softType", "0");
        inner.put("timeStamp", ts);
        inner.put("version", cred.appVersion);

        String encryData = Codec.encrypt(inner.toString(), encKey);

        JSONObject signed = new JSONObject(inner.toString());
        signed.put("appChannel", cred.appChannel);
        signed.put("identifier", cred.identifier);
        signed.put("identifierType", Integer.parseInt(cred.identifierType));
        signed.put("imeiMD5", imeiMd5);
        signed.put("objective", cred.vin);
        signed.put("reqTimestamp", ts);
        signed.put("targetBrand", cred.vehicleBrand);
        signed.put("vehicleBrand", cred.vehicleBrand);

        String sign = Codec.signHash(Codec.canonical(signKey, signed));
        String plain = outer(cred, encryData, imeiMd5, ts, sign);
        plain = plain.substring(0, plain.lastIndexOf('}'))
                + ",\"checkcode\":\"" + Codec.sha256(plain) + "\"}";

        return "{\"request\":\"" + sealer.seal(plain) + "\"}";
    }

    /** 字段顺序固定：checkcode 必须是对这串字节的 SHA-256。 */
    private static String outer(Cred c, String encryData, String imeiMd5, String ts, String sign) {
        StringBuilder sb = new StringBuilder("{\"appChannel\":\"");
        sb.append(c.appChannel)
                .append("\",\"encryData\":\"").append(encryData)
                .append("\",\"identifier\":\"").append(c.identifier)
                .append("\",\"identifierType\":").append(c.identifierType)
                .append(",\"imeiMD5\":\"").append(imeiMd5).append("\"");
        if (c.vin != null && !c.vin.isEmpty()) {
            sb.append(",\"objective\":\"").append(c.vin).append("\"");
        } else {
            sb.append(",\"objective\":null");
        }
        sb.append(",\"outModelTypes\":null,\"reqTimestamp\":\"").append(ts).append("\"");
        sb.append(",\"scene\":\"my_page\"");
        sb.append(",\"sign\":\"").append(sign).append("\"");
        sb.append(",\"softType\":null,\"targetBrand\":\"").append(c.vehicleBrand).append("\"");
        sb.append(",\"vehicleBrand\":\"").append(c.vehicleBrand).append("\"");
        sb.append(",\"version\":null,\"ostype\":\"").append(c.ostype).append("\"");
        sb.append(",\"imei\":\"").append(c.imei).append("\"");
        sb.append(",\"mac\":\"").append(c.mac).append("\",\"model\":\"").append(c.model).append("\"");
        sb.append(",\"sdk\":\"").append(c.sdk).append("\"");
        sb.append(",\"mod\":\"").append(c.manufacturer).append("\"");
        sb.append(",\"serviceTime\":\"").append(System.currentTimeMillis()).append("\"}");
        return sb.toString();
    }

    private static String post(String url, String body, Cred c) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setDoOutput(true);
        conn.setRequestProperty("accept-encoding", "identity");
        conn.setRequestProperty("content-type", "application/json; charset=UTF-8");
        conn.setRequestProperty("user-agent", "okhttp/4.12.0");
        conn.setRequestProperty("version", c.appVersion);
        conn.setRequestProperty("platform", "ANDROID");
        conn.setRequestProperty("BrandFlag", c.vehicleBrand);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        in.close();
        String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        if (code != 200) {
            throw new IllegalStateException("HTTP " + code + " " + text);
        }
        return text;
    }
}
