package com.foobnix.drive.kosync;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * The KOReader progress sync protocol ("kosync"), as KOReader's own sync server and Komga speak it:
 * one position per book, the last one sent. Creating accounts is not part of it here.
 */
public class KosyncClient {

    /** Any answer that is not 2xx. */
    public static class HttpException extends IOException {
        public final int code;

        public HttpException(int code, String message) {
            super(code + " " + message);
            this.code = code;
        }

        public boolean isRejected() {
            return code == 401 || code == 403;
        }

        /** The server is there but not well: worth another try later, unlike a refusal. */
        public boolean isTemporary() {
            return code >= 500 || code == 408 || code == 429;
        }
    }

    /** A position as the server keeps it. */
    public static class Position {
        public String document = "";
        /** 0..1 */
        public float percentage;
        /** A page number, or for an EPUB a place in KOReader's notation. */
        public String progress = "";
        public String device = "";
        public String deviceId = "";

        /**
         * The chapter of an EPUB, from 1, when the position is only its start; else 0. Komga keeps
         * no more of a place than this, whatever it was sent, and the percentage is the start's too.
         */
        int chapterStart() {
            final Matcher m = CHAPTER_START.matcher(progress);
            return m.find() ? Integer.parseInt(m.group(1)) : 0;
        }

        /** Tells this position from the next one; the protocol as Komga serves it has no time. */
        String signature() {
            return deviceId + "|" + device + "|" + progress + "|" + String.format(Locale.US, "%.4f", percentage);
        }
    }

    private static final Pattern CHAPTER_START = Pattern.compile("DocFragment\\[(\\d{1,6})]\\.0$");
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final String ACCEPT = "application/vnd.koreader.v1+json";

    private final String root;
    private final String user;
    private final String key;
    private final OkHttpClient client;

    /** @param base the client whose proxy and TLS settings are used; tests pass a plain one */
    public KosyncClient(String server, String user, String password, OkHttpClient base) {
        this.root = normalize(server);
        this.user = user == null ? "" : user;
        this.key = md5((password == null ? "" : password).getBytes(StandardCharsets.UTF_8));
        this.client = base.newBuilder()
                .cache(null)
                .authenticator(okhttp3.Authenticator.NONE)
                // A redirected PUT would arrive as a GET
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build();
    }

    /** "books.example.com/koreader/" to "https://books.example.com/koreader" */
    public static String normalize(String server) {
        String s = server == null ? "" : server.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s.contains("://") ? s : "https://" + s;
    }

    /** Fails unless a sync server is there and accepts the account. */
    public void authorize() throws IOException {
        final String body = execute(request("/users/auth").build());
        try {
            // A web page answers 200 to anything: only the server's own answer counts
            new JSONObject(body).getString("authorized");
        } catch (JSONException e) {
            throw new IOException("Not a KOReader sync server: " + root);
        }
    }

    /** The last position sent for a book, by any device; null when there is none. */
    public Position get(String document) throws IOException {
        final String body = execute(request("/syncs/progress/" + document).build());
        try {
            final JSONObject json = new JSONObject(body);
            if (!json.has("percentage") || json.isNull("percentage")) {
                // Without a position servers answer 200 with {} or a message
                return null;
            }
            final Position p = new Position();
            p.document = document;
            p.percentage = (float) json.getDouble("percentage");
            p.progress = json.isNull("progress") ? "" : json.optString("progress");
            p.device = json.isNull("device") ? "" : json.optString("device");
            p.deviceId = json.isNull("device_id") ? "" : json.optString("device_id");
            return p;
        } catch (JSONException e) {
            return null;
        }
    }

    public void put(Position p) throws IOException {
        final JSONObject json = new JSONObject();
        try {
            json.put("document", p.document);
            json.put("percentage", Math.round(p.percentage * 10000) / 10000.0);
            json.put("progress", p.progress);
            json.put("device", p.device);
            json.put("device_id", p.deviceId);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        final byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
        execute(request("/syncs/progress").put(RequestBody.create(body, JSON)).build());
    }

    private Request.Builder request(String path) throws IOException {
        try {
            return new Request.Builder()
                    .url(root + path)
                    .header("Accept", ACCEPT)
                    .header("x-auth-user", user)
                    .header("x-auth-key", key);
        } catch (IllegalArgumentException e) {
            // An address or a key no request can be made of. OkHttp's message can quote the value
            throw new IOException("Wrong server address or user name");
        }
    }

    private String execute(Request request) throws IOException {
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new HttpException(response.code(), response.message());
            }
            return response.body() == null ? "" : response.body().string();
        }
    }

    /**
     * What KOReader knows a book by: the MD5 of twelve samples of 1 KB, ever further apart
     * (util.partialMD5 there). The file's name and place do not matter.
     */
    public static String partialMd5(File file) throws IOException {
        final MessageDigest digest = digest();
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            final byte[] sample = new byte[1024];
            for (int i = -1; i <= 10; i++) {
                // KOReader shifts by -2 for the first, which wraps around to 0
                final long at = i < 0 ? 0 : 1024L << (2 * i);
                if (at >= in.length()) {
                    break;
                }
                in.seek(at);
                int size = 0;
                int read;
                while (size < sample.length && (read = in.read(sample, size, sample.length - size)) > 0) {
                    size += read;
                }
                digest.update(sample, 0, size);
            }
        }
        return hex(digest.digest());
    }

    static String md5(byte[] data) {
        return hex(digest().digest(data));
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] data) {
        final StringBuilder b = new StringBuilder();
        for (byte x : data) {
            b.append(String.format(Locale.US, "%02x", x));
        }
        return b.toString();
    }
}
