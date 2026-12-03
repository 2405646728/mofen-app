package com.molin.mofen;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 记录镜像 + GitHub 私有仓库备份。
 *
 * 记录 JSON 由网页层镜像到 files/mofen_records.json；JobScheduler 每晚读取镜像，
 * 按本地日期拆分后写入私有仓库的 records/YYYY-MM-DD/records.json 和 records.csv。
 * GitHub token 只保存在本机 SharedPreferences，不进入源码和 APK。
 */
final class CloudSync {

    static final String PREFS = "mofen_cloud";
    static final String KEY_TOKEN = "token";
    static final String KEY_LAST_SYNC = "last_sync";
    static final String KEY_LAST_RESULT = "last_result";
    static final String KEY_LAST_OK = "last_ok";
    static final String KEY_HASH_PREFIX = "hash_";
    static final String MIRROR_FILE = "mofen_records.json";
    static final String API = "https://api.github.com";
    static final int JOB_ID = 42017;

    private static final Object LOCK = new Object();
    private static boolean syncing = false;

    private CloudSync() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String token(Context c) {
        return prefs(c).getString(KEY_TOKEN, "");
    }

    static boolean isConfigured(Context c) {
        String t = token(c);
        return t != null && !t.trim().isEmpty()
                && CloudConfig.RECORDS_REPO != null
                && !CloudConfig.RECORDS_REPO.contains("OWNER");
    }

    static void saveToken(Context c, String t) {
        SharedPreferences p = prefs(c);
        String old = p.getString(KEY_TOKEN, "");
        SharedPreferences.Editor e = p.edit().putString(KEY_TOKEN, t);
        if (!t.equals(old)) {
            for (String k : new ArrayList<>(p.getAll().keySet())) {
                if (k.startsWith(KEY_HASH_PREFIX)) e.remove(k);
            }
        }
        e.apply();
    }

    static void clearToken(Context c) {
        prefs(c).edit().clear().apply();
    }

    static boolean mirrorRecords(Context c, String json) {
        if (json == null) return false;
        File tmp = new File(c.getFilesDir(), MIRROR_FILE + ".tmp");
        File dst = new File(c.getFilesDir(), MIRROR_FILE);
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
            out.close();
            out = null;
            if (dst.exists() && !dst.delete()) return false;
            return tmp.renameTo(dst);
        } catch (Exception e) {
            return false;
        } finally {
            if (out != null) {
                try { out.close(); } catch (Exception ignored) {}
            }
            if (tmp.exists() && !dst.exists()) {
                // 保留临时文件没有意义，下一次镜像会重写
                tmp.delete();
            }
        }
    }

    static String readMirror(Context c) {
        File f = new File(c.getFilesDir(), MIRROR_FILE);
        if (!f.exists()) return "null";
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "null";
        } finally {
            if (in != null) {
                try { in.close(); } catch (Exception ignored) {}
            }
        }
    }

    static JSONObject status(Context c) {
        JSONObject o = new JSONObject();
        try {
            o.put("configured", isConfigured(c));
            o.put("repo", CloudConfig.RECORDS_REPO);
            o.put("lastSync", prefs(c).getLong(KEY_LAST_SYNC, 0L));
            o.put("lastResult", prefs(c).getString(KEY_LAST_RESULT, ""));
            o.put("ok", prefs(c).getBoolean(KEY_LAST_OK, false));
        } catch (Exception ignored) {}
        return o;
    }

    private static void remember(Context c, boolean ok, String message) {
        prefs(c).edit()
                .putLong(KEY_LAST_SYNC, System.currentTimeMillis())
                .putString(KEY_LAST_RESULT, message == null ? "" : message)
                .putBoolean(KEY_LAST_OK, ok)
                .apply();
    }

    static void validateToken(String token) throws Exception {
        if (token == null || token.trim().isEmpty()) throw new Exception("令牌为空");
        if (!isConfiguredRepo()) throw new Exception("仓库还没配置");
        HttpURLConnection conn = null;
        try {
            conn = open("GET", API + "/repos/" + CloudConfig.RECORDS_REPO, token.trim());
            int code = conn.getResponseCode();
            String body = readText(conn, code >= 400);
            if (code != 200) {
                String extra = code == 401 ? "（令牌无效）" : code == 404 ? "（仓库不可见）" : "";
                throw new Exception("HTTP " + code + extra + (body.isEmpty() ? "" : " " + shortText(body)));
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean isConfiguredRepo() {
        return CloudConfig.RECORDS_REPO != null
                && !CloudConfig.RECORDS_REPO.contains("OWNER")
                && CloudConfig.RECORDS_REPO.indexOf('/') > 0;
    }

    static final class Result {
        final boolean ok;
        final String message;

        Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    static Result sync(Context c) {
        synchronized (LOCK) {
            if (syncing) return new Result(false, "正在备份，请稍候");
            syncing = true;
        }
        try {
            if (!isConfigured(c)) {
                remember(c, false, "云备份未开启");
                return new Result(false, "云备份未开启");
            }

            String raw = readMirror(c);
            if (raw == null || raw.trim().isEmpty() || "null".equals(raw.trim())) {
                remember(c, true, "暂无记录");
                return new Result(true, "暂无记录");
            }

            JSONObject root = new JSONObject(raw);
            JSONArray arr = root.optJSONArray("records");
            if (arr == null || arr.length() == 0) {
                remember(c, true, "暂无记录");
                return new Result(true, "暂无记录");
            }

            SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            Map<String, List<JSONObject>> days = new TreeMap<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.optJSONObject(i);
                if (r == null) continue;
                long ts = r.optLong("ts", 0L);
                if (ts <= 0L) continue;
                String day = dayFmt.format(new Date(ts));
                List<JSONObject> list = days.get(day);
                if (list == null) {
                    list = new ArrayList<>();
                    days.put(day, list);
                }
                list.add(r);
            }

            if (days.isEmpty()) {
                remember(c, true, "暂无记录");
                return new Result(true, "暂无记录");
            }

            Comparator<JSONObject> byTs = new Comparator<JSONObject>() {
                @Override public int compare(JSONObject a, JSONObject b) {
                    return Long.compare(a.optLong("ts", 0L), b.optLong("ts", 0L));
                }
            };

            int uploaded = 0;
            int skipped = 0;
            for (Map.Entry<String, List<JSONObject>> e : days.entrySet()) {
                List<JSONObject> list = e.getValue();
                Collections.sort(list, byTs);
                String day = e.getKey();
                byte[] json = buildDayJson(day, list);
                byte[] csv = buildDayCsv(list);
                if (uploadFile(c, day, "records.json", json, list.size())) uploaded++;
                else skipped++;
                if (uploadFile(c, day, "records.csv", csv, list.size())) uploaded++;
                else skipped++;
            }

            String msg = "已备份 " + uploaded + " 个文件";
            if (skipped > 0) msg += "，跳过 " + skipped + " 个未变化";
            remember(c, true, msg);
            return new Result(true, msg);
        } catch (Exception e) {
            String msg = "备份失败：" + shortText(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            remember(c, false, msg);
            return new Result(false, msg);
        } finally {
            synchronized (LOCK) { syncing = false; }
        }
    }

    private static byte[] buildDayJson(String day, List<JSONObject> list) throws Exception {
        JSONObject root = new JSONObject();
        root.put("date", day);
        root.put("count", list.size());

        double totalWeight = 0d;
        double totalAmount = 0d;
        double cash = 0d;
        double wechat = 0d;
        double unpaid = 0d;
        long latest = 0L;
        JSONArray out = new JSONArray();
        SimpleDateFormat timeFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);

        for (JSONObject r : list) {
            JSONObject o = new JSONObject();
            long ts = r.optLong("ts", 0L);
            double weight = r.optDouble("weight", 0d);
            double price = r.optDouble("price", 0d);
            double exact = r.optDouble("exact", 0d);
            boolean paid = r.optBoolean("paid", false);
            String method = r.optString("payMethod", "");
            Object bucket = r.opt("bucket");

            o.put("id", r.optString("id", ""));
            o.put("name", r.optString("name", ""));
            if (bucket == null || bucket == JSONObject.NULL) o.put("bucket", JSONObject.NULL);
            else o.put("bucket", bucket);
            o.put("typeKey", r.optString("typeKey", ""));
            o.put("typeName", r.optString("typeName", ""));
            o.put("rate", r.optDouble("rate", 0d));
            o.put("weight", weight);
            o.put("price", price);
            o.put("exact", exact);
            o.put("paid", paid);
            if (paid) o.put("payMethod", method);
            else o.put("payMethod", JSONObject.NULL);
            o.put("ts", ts);
            o.put("time", timeFmt.format(new Date(ts)));
            out.put(o);

            totalWeight += weight;
            totalAmount += price;
            if (paid) {
                if ("wechat".equals(method)) wechat += price;
                else cash += price;
            } else {
                unpaid += price;
            }
            if (ts > latest) latest = ts;
        }

        root.put("totalWeight", round2(totalWeight));
        root.put("totalAmount", round2(totalAmount));
        root.put("receivedCash", round2(cash));
        root.put("receivedWechat", round2(wechat));
        root.put("unpaidAmount", round2(unpaid));
        root.put("updatedAt", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(new Date(latest)));
        root.put("records", out);
        return root.toString(2).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] buildDayCsv(List<JSONObject> list) throws Exception {
        DecimalFormat num = new DecimalFormat("0.##", new DecimalFormatSymbols(Locale.US));
        DecimalFormat money = new DecimalFormat("0.00", new DecimalFormatSymbols(Locale.US));
        SimpleDateFormat timeFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');
        sb.append("时间,桶号,顾客,品种,单价(元/100斤),重量(斤),应收(元),实际(元),收款方式,记录ID\r\n");
        for (JSONObject r : list) {
            long ts = r.optLong("ts", 0L);
            Object bucket = r.opt("bucket");
            String bucketText = (bucket == null || bucket == JSONObject.NULL) ? "" : String.valueOf(bucket);
            boolean paid = r.optBoolean("paid", false);
            String method = r.optString("payMethod", "");
            String pay = !paid ? "未收" : ("wechat".equals(method) ? "微信" : "现金");
            sb.append(csv(timeFmt.format(new Date(ts)))).append(',')
                    .append(csv(bucketText)).append(',')
                    .append(csv(r.optString("name", ""))).append(',')
                    .append(csv(r.optString("typeName", ""))).append(',')
                    .append(csv(num.format(r.optDouble("rate", 0d)))).append(',')
                    .append(csv(num.format(r.optDouble("weight", 0d)))).append(',')
                    .append(csv(num.format(r.optDouble("price", 0d)))).append(',')
                    .append(csv(money.format(r.optDouble("exact", 0d)))).append(',')
                    .append(csv(pay)).append(',')
                    .append(csv(r.optString("id", ""))).append("\r\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String csv(String s) {
        if (s == null) return "";
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    /** 返回 true 表示本次上传了新内容，false 表示远端或本地哈希显示未变化。 */
    private static boolean uploadFile(Context c, String day, String fileName, byte[] data, int count)
            throws Exception {
        String path = "records/" + day + "/" + fileName;
        String hash = sha256(data);
        SharedPreferences p = prefs(c);
        String stored = p.getString(KEY_HASH_PREFIX + path, "");
        if (hash.equals(stored)) return false;

        String api = API + "/repos/" + CloudConfig.RECORDS_REPO + "/contents/" + path;
        String token = token(c);
        String sha = null;
        HttpURLConnection get = null;
        try {
            get = open("GET", api, token);
            int code = get.getResponseCode();
            if (code == 200) {
                String body = readText(get, false);
                JSONObject existing = new JSONObject(body);
                sha = existing.optString("sha", "");
                String content = existing.optString("content", "");
                if (!content.isEmpty()) {
                    byte[] remote = Base64.decode(content.replace("\n", "").replace("\r", ""), Base64.DEFAULT);
                    if (java.util.Arrays.equals(remote, data)) {
                        p.edit().putString(KEY_HASH_PREFIX + path, hash).apply();
                        return false;
                    }
                }
            } else if (code != 404) {
                String body = readText(get, true);
                throw new Exception("HTTP " + code + (body.isEmpty() ? "" : " " + shortText(body)));
            }
        } finally {
            if (get != null) get.disconnect();
        }

        JSONObject body = new JSONObject();
        body.put("message", "记录 " + day + " · " + count + " 笔 · " + fileName);
        body.put("content", Base64.encodeToString(data, Base64.NO_WRAP));
        if (sha != null && !sha.isEmpty()) body.put("sha", sha);

        HttpURLConnection put = null;
        try {
            put = open("PUT", api, token);
            put.setDoOutput(true);
            put.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            put.setFixedLengthStreamingMode(payload.length);
            OutputStream os = put.getOutputStream();
            os.write(payload);
            os.close();
            int code = put.getResponseCode();
            if (code != 200 && code != 201) {
                String resp = readText(put, true);
                throw new Exception("HTTP " + code + (resp.isEmpty() ? "" : " " + shortText(resp)));
            }
        } finally {
            if (put != null) put.disconnect();
        }

        p.edit().putString(KEY_HASH_PREFIX + path, hash).apply();
        return true;
    }

    private static HttpURLConnection open(String method, String url, String token) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        conn.setRequestProperty("User-Agent", "MolinMofen-Android");
        return conn;
    }

    private static String readText(HttpURLConnection conn, boolean error) throws IOException {
        InputStream is = error ? conn.getErrorStream() : conn.getInputStream();
        if (is == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        return sb.toString();
    }

    private static String shortText(String s) {
        if (s == null) return "";
        String one = s.replace('\n', ' ').replace('\r', ' ').trim();
        return one.length() > 180 ? one.substring(0, 180) : one;
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    private static double round2(double v) {
        return Math.round(v * 100d) / 100d;
    }

    static boolean shouldCatchUp(Context c) {
        if (!isConfigured(c)) return false;
        Calendar two = Calendar.getInstance();
        two.set(Calendar.HOUR_OF_DAY, 2);
        two.set(Calendar.MINUTE, 5);
        two.set(Calendar.SECOND, 0);
        two.set(Calendar.MILLISECOND, 0);
        long now = System.currentTimeMillis();
        if (now < two.getTimeInMillis()) return false;
        return prefs(c).getLong(KEY_LAST_SYNC, 0L) < two.getTimeInMillis();
    }

    static void scheduleNext(Context c, boolean force) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        if (!isConfigured(c)) {
            js.cancel(JOB_ID);
            return;
        }
        if (!force && js.getPendingJob(JOB_ID) != null) return;
        if (force) js.cancel(JOB_ID);

        Calendar now = Calendar.getInstance();
        Calendar target = (Calendar) now.clone();
        target.set(Calendar.HOUR_OF_DAY, 2);
        target.set(Calendar.MINUTE, 5);
        target.set(Calendar.SECOND, 0);
        target.set(Calendar.MILLISECOND, 0);
        if (!target.after(now)) target.add(Calendar.DAY_OF_YEAR, 1);
        long delay = Math.max(1000L, target.getTimeInMillis() - now.getTimeInMillis());

        JobInfo.Builder builder = new JobInfo.Builder(
                JOB_ID, new ComponentName(c, CloudSyncJobService.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setMinimumLatency(delay);
        try {
            js.schedule(builder.build());
        } catch (Exception ignored) {}
    }
}
