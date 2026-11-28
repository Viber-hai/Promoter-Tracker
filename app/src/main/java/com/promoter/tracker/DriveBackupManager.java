package com.promoter.tracker;

import android.content.Context;
import android.accounts.Account;
import android.util.Base64;

import com.google.android.gms.auth.GoogleAuthUtil;
import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Private, encrypted Drive app-data backups. No user Drive files are read. */
final class DriveBackupManager {
    static final String SCOPE = "https://www.googleapis.com/auth/drive.appdata";
    private static final String BASE = "https://www.googleapis.com/drive/v3/files";
    private DriveBackupManager() {}

    static boolean connected(Context context) {
        GoogleSignInAccount account = GoogleSignIn.getLastSignedInAccount(context);
        return account != null && account.getAccount() != null && account.getGrantedScopes().contains(
                new com.google.android.gms.common.api.Scope(SCOPE));
    }

    static String accountEmail(Context context) {
        GoogleSignInAccount account = GoogleSignIn.getLastSignedInAccount(context);
        return connected(context) ? account.getEmail() : null;
    }

    private static String token(Context context) throws Exception {
        GoogleSignInAccount signedIn = GoogleSignIn.getLastSignedInAccount(context);
        Account account = signedIn == null ? null : signedIn.getAccount();
        if (account == null || !connected(context)) throw new IOException("Connect your Google account in Backup & Restore first.");
        return GoogleAuthUtil.getToken(context, account, "oauth2:" + SCOPE);
    }

    private static byte[] request(Context context, String method, String url, byte[] body, String type) throws Exception {
        Exception lastError = null;
        boolean safeToRetry = "GET".equals(method) || "DELETE".equals(method);
        for (int attempt = 0; attempt < 3; attempt++) {
            String accessToken = token(context);
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(url).openConnection();
                connection.setRequestMethod(method);
                connection.setConnectTimeout(25000);
                connection.setReadTimeout(45000);
                connection.setRequestProperty("Authorization", "Bearer " + accessToken);
                connection.setRequestProperty("Accept", "application/json, application/octet-stream");
                if (type != null) connection.setRequestProperty("Content-Type", type);
                if (body != null) {
                    connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(body.length);
                    try (OutputStream out = connection.getOutputStream()) { out.write(body); }
                }
                int status = connection.getResponseCode();
                InputStream input = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
                byte[] response = input == null ? new byte[0] : readAll(input, 8 * 1024 * 1024);
                if (status >= 200 && status < 300) return response;
                String detail = new String(response, StandardCharsets.UTF_8);
                IOException httpError = new IOException("Google Drive returned HTTP " + status + ". " + detail.substring(0, Math.min(240, detail.length())));
                if (status == HttpURLConnection.HTTP_UNAUTHORIZED && attempt == 0) {
                    GoogleAuthUtil.clearToken(context, accessToken);
                    lastError = httpError;
                    continue;
                }
                if (safeToRetry && attempt < 2 && (status == 408 || status == 429 || status == 500 || status == 502 || status == 503 || status == 504)) {
                    lastError = httpError;
                    Thread.sleep(700L * (attempt + 1));
                    continue;
                }
                throw httpError;
            } catch (IOException e) {
                lastError = e;
                if (!safeToRetry || attempt >= 2) throw e;
                if (e.getMessage() != null && e.getMessage().startsWith("Google Drive returned HTTP ")) throw e;
                Thread.sleep(700L * (attempt + 1));
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        throw lastError == null ? new IOException("Google Drive request failed. Please try again.") : lastError;
    }

    private static byte[] readAll(InputStream input, int limit) throws IOException {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int n;
            while ((n = in.read(buffer)) != -1) {
                if (out.size() + n > limit) throw new IOException("Google Drive backup exceeds the size limit.");
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    static String upload(Context context, String json, String kind) throws Exception {
        if (json == null || json.isEmpty() || json.length() > 5 * 1024 * 1024) throw new IOException("Invalid backup size.");
        byte[] encrypted = BackupCrypto.encryptBackup(context, json);
        String name = "promoter-tracker-" + ("automatic".equals(kind) ? "automatic" : "manual") + "-"
                + new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date()) + ".ptbackup";
        JSONObject meta = new JSONObject();
        meta.put("name", name);
        meta.put("parents", new JSONArray().put("appDataFolder"));
        meta.put("mimeType", "application/octet-stream");
        String boundary = "ptbackup" + System.currentTimeMillis();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"
                + meta + "\r\n--" + boundary + "\r\nContent-Type: application/octet-stream\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        body.write(encrypted);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        byte[] response = request(context, "POST",
                "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name",
                body.toByteArray(), "multipart/related; boundary=" + boundary);
        JSONObject created = new JSONObject(new String(response, StandardCharsets.UTF_8));
        if (!created.has("id")) throw new IOException("Drive did not confirm the backup.");
        return name;
    }

    static JSONArray list(Context context) throws Exception {
        JSONArray all = new JSONArray();
        String pageToken = null;
        do {
            String url = BASE + "?spaces=appDataFolder&q=" +
                    java.net.URLEncoder.encode("name contains 'promoter-tracker-' and trashed = false", "UTF-8") +
                    "&fields=nextPageToken,files(id,name,createdTime,size)&orderBy=createdTime%20desc&pageSize=100";
            if (pageToken != null) url += "&pageToken=" + java.net.URLEncoder.encode(pageToken, "UTF-8");
            JSONObject response = new JSONObject(new String(request(context, "GET", url, null, null), StandardCharsets.UTF_8));
            JSONArray page = response.optJSONArray("files");
            if (page != null) for (int i = 0; i < page.length(); i++) all.put(page.getJSONObject(i));
            pageToken = response.optString("nextPageToken", null);
        } while (pageToken != null && !pageToken.isEmpty());
        return all;
    }

    static void delete(Context context, String id) throws Exception {
        if (id == null || !id.matches("[A-Za-z0-9_-]{8,200}"))
            throw new IOException("Invalid backup identifier.");
        request(context, "DELETE", BASE + "/" + id, null, null);
    }

    static String downloadEncoded(Context context, String id) throws Exception {
        if (id == null || !id.matches("[A-Za-z0-9_-]{8,200}")) throw new IOException("Invalid backup identifier.");
        byte[] encrypted = request(context, "GET", BASE + "/" + id + "?alt=media", null, null);
        return Base64.encodeToString(encrypted, Base64.NO_WRAP);
    }
}
