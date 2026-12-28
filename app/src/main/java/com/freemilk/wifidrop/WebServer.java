package com.freemilk.wifidrop;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Petit serveur HTTP sans dépendance, embarqué dans l'application.
 * Il sert la page web envoyée à l'iPhone et reçoit les fichiers.
 */
public class WebServer {

    public interface Listener {
        void onFilesChanged();
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset ASCII = Charset.forName("US-ASCII");

    private volatile File dir;
    private final byte[] indexHtml;
    private final Listener listener;

    private ServerSocket serverSocket;
    private ExecutorService pool;
    private volatile boolean running;
    private volatile int port = -1;

    public WebServer(File dir, byte[] indexHtml, Listener listener) {
        this.dir = dir;
        this.indexHtml = indexHtml;
        this.listener = listener;
    }

    public int getPort() {
        return port;
    }

    public void setDir(File dir) {
        this.dir = dir;
    }

    /** Démarre le serveur sur le premier port libre à partir de firstPort. */
    public int start(int firstPort, int attempts) throws IOException {
        IOException last = null;
        for (int i = 0; i < attempts; i++) {
            int candidate = firstPort + i;
            try {
                ServerSocket socket = new ServerSocket(candidate);
                serverSocket = socket;
                port = candidate;
                running = true;
                pool = Executors.newCachedThreadPool();
                Thread thread = new Thread(this::acceptLoop, "wifidrop-http");
                thread.setDaemon(true);
                thread.start();
                return candidate;
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("Aucun port disponible");
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                pool.execute(() -> handle(socket));
            } catch (IOException e) {
                if (!running) {
                    break;
                }
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(180_000);
            InputStream in = new BufferedInputStream(s.getInputStream(), 1 << 16);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 1 << 16);

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim());
                }
            }

            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }
            Map<String, String> params = parseQuery(query);

            if ("GET".equals(method) && (path.equals("/") || path.equals("/index.html"))) {
                send(out, 200, "text/html; charset=utf-8", indexHtml, null);
            } else if ("GET".equals(method) && path.equals("/api/files")) {
                sendJson(out, 200, filesJson());
            } else if ("GET".equals(method) && path.equals("/api/download")) {
                sendDownload(out, params.get("name"));
            } else if ("PUT".equals(method) && path.equals("/api/upload")) {
                receiveUpload(in, out, headers, params.get("name"));
            } else if ("DELETE".equals(method) && path.equals("/api/file")) {
                deleteFile(out, params.get("name"));
            } else if ("GET".equals(method) && path.equals("/favicon.ico")) {
                send(out, 204, "image/x-icon", new byte[0], null);
            } else {
                sendJson(out, 404, "{\"error\":\"introuvable\"}");
            }
            out.flush();
        } catch (Exception e) {
            // connexion coupée, rien à faire
        }
    }

    private void receiveUpload(InputStream in, OutputStream out,
                               Map<String, String> headers, String rawName) throws IOException {
        if (rawName == null || rawName.trim().isEmpty()) {
            sendJson(out, 400, "{\"error\":\"nom manquant\"}");
            return;
        }
        String expect = headers.get("expect");
        if (expect != null && expect.toLowerCase(Locale.ROOT).contains("100-continue")) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(ASCII));
            out.flush();
        }

        File target = uniqueTarget(sanitize(rawName));
        File temp = new File(dir, ".part-" + System.nanoTime());

        long contentLength = -1;
        String cl = headers.get("content-length");
        if (cl != null) {
            try {
                contentLength = Long.parseLong(cl.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        String te = headers.get("transfer-encoding");
        boolean chunked = te != null && te.toLowerCase(Locale.ROOT).contains("chunked");

        try (FileOutputStream fos = new FileOutputStream(temp)) {
            if (chunked) {
                copyChunked(in, fos);
            } else if (contentLength >= 0) {
                copyExactly(in, fos, contentLength);
            } else {
                copyToEnd(in, fos);
            }
        }

        if (!temp.renameTo(target)) {
            if (target.exists()) {
                target.delete();
            }
            if (!temp.renameTo(target)) {
                copyFile(temp, target);
                temp.delete();
            }
        }
        if (listener != null) {
            listener.onFilesChanged();
        }
        sendJson(out, 200, "{\"ok\":true,\"name\":" + jsonString(target.getName()) + "}");
    }

    private void deleteFile(OutputStream out, String rawName) throws IOException {
        File file = resolve(rawName);
        if (file == null || !file.isFile()) {
            sendJson(out, 404, "{\"error\":\"introuvable\"}");
            return;
        }
        boolean ok = file.delete();
        if (ok && listener != null) {
            listener.onFilesChanged();
        }
        sendJson(out, ok ? 200 : 500, "{\"ok\":" + ok + "}");
    }

    private void sendDownload(OutputStream out, String rawName) throws IOException {
        File file = resolve(rawName);
        if (file == null || !file.isFile()) {
            sendJson(out, 404, "{\"error\":\"introuvable\"}");
            return;
        }
        String name = file.getName();
        String headers = "Content-Type: " + contentTypeFor(name) + "\r\n"
                + "Content-Length: " + file.length() + "\r\n"
                + "Content-Disposition: attachment; filename=\"" + asciiName(name)
                + "\"; filename*=UTF-8''" + urlEncode(name) + "\r\n"
                + "Cache-Control: no-store\r\n";
        writeHead(out, 200, headers);
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = fis.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
    }

    private String filesJson() {
        List<File> files = new ArrayList<>();
        File[] list = dir.listFiles();
        if (list != null) {
            for (File file : list) {
                if (file.isFile() && !file.getName().startsWith(".")) {
                    files.add(file);
                }
            }
        }
        Collections.sort(files, (a, b) -> {
            long ta = a.lastModified();
            long tb = b.lastModified();
            return ta == tb ? 0 : (ta < tb ? 1 : -1);
        });
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < files.size(); i++) {
            File file = files.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":").append(jsonString(file.getName()))
                    .append(",\"size\":").append(file.length())
                    .append(",\"time\":").append(file.lastModified())
                    .append('}');
        }
        return sb.append(']').toString();
    }

    private File uniqueTarget(String name) {
        File candidate = new File(dir, name);
        if (!candidate.exists()) {
            return candidate;
        }
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 2; i < 10000; i++) {
            candidate = new File(dir, base + " (" + i + ")" + ext);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(dir, System.currentTimeMillis() + "-" + name);
    }

    private File resolve(String rawName) {
        if (rawName == null) {
            return null;
        }
        String name = rawName.trim();
        if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) {
            return null;
        }
        return new File(dir, name);
    }

    private static String sanitize(String raw) {
        String name = raw.replace('\\', '_').replace('/', '_').trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 32 && c != 127) {
                sb.append(c);
            }
        }
        name = sb.toString().trim();
        while (name.startsWith(".")) {
            name = name.substring(1);
        }
        if (name.isEmpty()) {
            name = "fichier";
        }
        if (name.length() > 160) {
            String ext = "";
            int dot = name.lastIndexOf('.');
            if (dot > 0 && name.length() - dot <= 12) {
                ext = name.substring(dot);
            }
            name = name.substring(0, 160 - ext.length()) + ext;
        }
        return name;
    }

    private static String contentTypeFor(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".apk")) {
            return "application/vnd.android.package-archive";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".pdf")) {
            return "application/pdf";
        }
        if (lower.endsWith(".txt")) {
            return "text/plain; charset=utf-8";
        }
        if (lower.endsWith(".mp4")) {
            return "video/mp4";
        }
        if (lower.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (lower.endsWith(".zip")) {
            return "application/zip";
        }
        return "application/octet-stream";
    }

    private static String asciiName(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '"' || c == '\\' || c < 32 || c > 126) {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String urlEncode(String value) {
        StringBuilder sb = new StringBuilder();
        byte[] bytes = value.getBytes(UTF8);
        for (byte b : bytes) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format("%02X", c));
            }
        }
        return sb.toString();
    }

    private static String jsonString(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 32) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> params = new HashMap<>();
        if (query == null || query.isEmpty()) {
            return params;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                params.put(URLDecoder.decode(key, "UTF-8"), URLDecoder.decode(value, "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return params;
    }

    private static void send(OutputStream out, int code, String type, byte[] body,
                             String extraHeaders) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(code).append(' ').append(statusText(code)).append("\r\n");
        head.append("Content-Type: ").append(type).append("\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Cache-Control: no-store\r\n");
        if (extraHeaders != null) {
            head.append(extraHeaders);
        }
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(UTF8));
        out.write(body);
    }

    private static void writeHead(OutputStream out, int code, String headers) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(code).append(' ').append(statusText(code)).append("\r\n");
        head.append(headers);
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(UTF8));
    }

    private static void sendJson(OutputStream out, int code, String json) throws IOException {
        send(out, code, "application/json; charset=utf-8", json.getBytes(UTF8), null);
    }

    private static String statusText(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 204:
                return "No Content";
            case 400:
                return "Bad Request";
            case 404:
                return "Not Found";
            case 500:
                return "Internal Server Error";
            default:
                return "OK";
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buffer.write(b);
            }
            if (buffer.size() > 16384) {
                break;
            }
        }
        if (b == -1 && buffer.size() == 0) {
            return null;
        }
        return new String(buffer.toByteArray(), UTF8);
    }

    private static void copyExactly(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buffer = new byte[1 << 16];
        long remaining = length;
        while (remaining > 0) {
            int max = (int) Math.min(buffer.length, remaining);
            int read = in.read(buffer, 0, max);
            if (read < 0) {
                break;
            }
            out.write(buffer, 0, read);
            remaining -= read;
        }
    }

    private static void copyToEnd(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[1 << 16];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            out.write(buffer, 0, read);
        }
    }

    private static void copyChunked(InputStream in, OutputStream out) throws IOException {
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) {
                break;
            }
            String trimmed = sizeLine.trim();
            int semi = trimmed.indexOf(';');
            if (semi >= 0) {
                trimmed = trimmed.substring(0, semi);
            }
            if (trimmed.isEmpty()) {
                continue;
            }
            int size;
            try {
                size = Integer.parseInt(trimmed, 16);
            } catch (NumberFormatException e) {
                break;
            }
            if (size == 0) {
                while (true) {
                    String trailer = readLine(in);
                    if (trailer == null || trailer.isEmpty()) {
                        break;
                    }
                }
                break;
            }
            copyExactly(in, out, size);
            readLine(in);
        }
    }

    private static void copyFile(File source, File target) throws IOException {
        try (FileInputStream in = new FileInputStream(source);
             FileOutputStream out = new FileOutputStream(target)) {
            copyToEnd(in, out);
        }
    }
}
