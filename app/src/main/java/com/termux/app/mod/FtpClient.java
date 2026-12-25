package com.termux.app.mod;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal passive-mode FTP client for backup export/import with URLs in the
 * form ftp://user:password@host:port/path, as specified. No external
 * dependency, works on a fresh Termux install.
 */
public class FtpClient implements AutoCloseable {

    public interface Progress {
        void onProgress(long done, long total);
    }

    private Socket control;
    private BufferedReader reader;
    private OutputStream writer;
    private final String host;
    private final int port;
    private final String user;
    private final String password;
    private final String path;

    private FtpClient(String host, int port, String user, String password, String path) {
        this.host = host;
        this.port = port;
        this.user = user;
        this.password = password;
        this.path = path;
    }

    public static boolean isFtpUrl(String s) {
        return s != null && s.trim().toLowerCase().startsWith("ftp://");
    }

    public static FtpClient fromUrl(String url) throws Exception {
        URI uri = new URI(url.trim());
        String userInfo = uri.getUserInfo();
        String user = "anonymous";
        String password = "anonymous@";
        if (userInfo != null && !userInfo.isEmpty()) {
            int colon = userInfo.indexOf(':');
            if (colon >= 0) {
                user = URLDecoder.decode(userInfo.substring(0, colon), "UTF-8");
                password = URLDecoder.decode(userInfo.substring(colon + 1), "UTF-8");
            } else {
                user = URLDecoder.decode(userInfo, "UTF-8");
                password = "";
            }
        }
        int port = uri.getPort() > 0 ? uri.getPort() : 21;
        String path = uri.getPath() == null ? "/" : URLDecoder.decode(uri.getPath(), "UTF-8");
        return new FtpClient(uri.getHost(), port, user, password, path);
    }

    public String getPath() { return path; }

    public void connect() throws IOException {
        control = new Socket(host, port);
        control.setSoTimeout(60000);
        reader = new BufferedReader(new InputStreamReader(control.getInputStream(), StandardCharsets.UTF_8));
        writer = control.getOutputStream();
        expect(220);
        command("USER " + user);
        int code = readReplyCode();
        if (code == 331) {
            command("PASS " + password);
            expect(230);
        } else if (code != 230) {
            throw new IOException("FTP login recusado (codigo " + code + ")");
        }
        command("TYPE I");
        expect(200);
    }

    private void command(String cmd) throws IOException {
        writer.write((cmd + "\r\n").getBytes(StandardCharsets.UTF_8));
        writer.flush();
    }

    private int readReplyCode() throws IOException {
        String line = reader.readLine();
        if (line == null) throw new IOException("FTP fechou a conexao");
        int code = parseCode(line);
        // Multi-line reply: "220-text" ... "220 text"
        if (line.length() > 3 && line.charAt(3) == '-') {
            String endPrefix = line.substring(0, 3) + " ";
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(endPrefix)) break;
            }
        }
        return code;
    }

    private String readReply() throws IOException {
        String line = reader.readLine();
        if (line == null) throw new IOException("FTP fechou a conexao");
        StringBuilder sb = new StringBuilder(line);
        if (line.length() > 3 && line.charAt(3) == '-') {
            String endPrefix = line.substring(0, 3) + " ";
            while ((line = reader.readLine()) != null) {
                sb.append('\n').append(line);
                if (line.startsWith(endPrefix)) break;
            }
        }
        return sb.toString();
    }

    private int parseCode(String line) {
        try {
            return Integer.parseInt(line.substring(0, 3));
        } catch (Exception e) {
            return -1;
        }
    }

    private void expect(int wanted) throws IOException {
        int code = readReplyCode();
        if (code != wanted)
            throw new IOException("FTP esperava " + wanted + ", veio " + code);
    }

    private Socket openData() throws IOException {
        command("PASV");
        String reply = readReply();
        Matcher m = Pattern.compile("\\((\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)\\)").matcher(reply);
        if (!m.find()) throw new IOException("FTP PASV nao entendido: " + reply);
        String dataHost = m.group(1) + "." + m.group(2) + "." + m.group(3) + "." + m.group(4);
        int dataPort = Integer.parseInt(m.group(5)) * 256 + Integer.parseInt(m.group(6));
        Socket data = new Socket(dataHost, dataPort);
        data.setSoTimeout(120000);
        return data;
    }

    /** Size of remote file, or -1 if the server does not report it. */
    public long size(String remotePath) {
        try {
            command("SIZE " + remotePath);
            String reply = readReply();
            if (parseCode(reply) == 213) {
                String[] parts = reply.trim().split("\\s+");
                return Long.parseLong(parts[parts.length - 1]);
            }
        } catch (Exception ignored) {}
        return -1;
    }

    /** Upload stream to remotePath, creating parent directories best-effort. */
    public long upload(InputStream in, String remotePath, long totalEstimate, Progress progress) throws IOException {
        makeParentDirs(remotePath);
        Socket data = openData();
        command("STOR " + remotePath);
        int code = readReplyCode();
        if (code != 150 && code != 125) {
            data.close();
            throw new IOException("FTP STOR recusado (codigo " + code + ")");
        }
        long done = 0;
        byte[] buffer = new byte[65536];
        try (OutputStream out = data.getOutputStream()) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                done += read;
                if (progress != null) progress.onProgress(done, totalEstimate);
            }
            out.flush();
        }
        data.close();
        expect(226);
        return done;
    }

    /** Download remotePath into out. Returns bytes transferred. */
    public long download(String remotePath, OutputStream out, Progress progress) throws IOException {
        long total = size(remotePath);
        Socket data = openData();
        command("RETR " + remotePath);
        int code = readReplyCode();
        if (code != 150 && code != 125) {
            data.close();
            throw new IOException("FTP RETR recusado (codigo " + code + ")");
        }
        long done = 0;
        byte[] buffer = new byte[65536];
        try (InputStream in = data.getInputStream()) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                done += read;
                if (progress != null) progress.onProgress(done, total);
            }
        }
        data.close();
        expect(226);
        return done;
    }

    private void makeParentDirs(String remotePath) {
        int slash = remotePath.lastIndexOf('/');
        if (slash <= 0) return;
        String dir = remotePath.substring(0, slash);
        String[] parts = dir.split("/");
        StringBuilder current = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            current.append('/').append(part);
            try {
                command("MKD " + current);
                readReply();
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void close() {
        try {
            if (control != null && !control.isClosed()) {
                try { command("QUIT"); } catch (Exception ignored) {}
                control.close();
            }
        } catch (Exception ignored) {}
    }
}
