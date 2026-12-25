package com.termux.app.mod;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import com.termux.R;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Export/import of the complete Termux backup exactly with the mechanism
 * specified by Kobra: a GNU tar with numeric-owner/xattrs/acls of {@code home}
 * and {@code usr} inside /data/data/com.termux/files, restored with the system
 * toybox tar into the same path. Destination/source is a text path, local or
 * ftp://user:password@host:port/path. Progress is shown in a notification.
 */
public class BackupManager {

    public interface Callback {
        /** Called on a background thread right before extraction overwrites home/usr. */
        void onBeforeExtract();
        void onDone(boolean success, String message);
    }

    private static final String CHANNEL_ID = "termux_mod_backup";
    private static final int NOTIF_EXPORT = 9101;
    private static final int NOTIF_IMPORT = 9102;
    public static final String BACKUP_FILE_NAME = "TERMUX-COMPLETO.tar";

    private final Context context;
    private final NotificationManager notifications;

    public BackupManager(Context context) {
        this.context = context.getApplicationContext();
        notifications = (NotificationManager) this.context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notifications != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "Backup do Termux", NotificationManager.IMPORTANCE_LOW);
            notifications.createNotificationChannel(channel);
        }
    }

    private File filesDir() {
        return new File(TermuxConstants.TERMUX_FILES_DIR_PATH);
    }

    private File prefixTar() {
        File tar = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "tar");
        return tar.canExecute() ? tar : null;
    }

    private void notifyProgress(int id, String title, long done, long total, String text) {
        if (notifications == null) return;
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true);
        if (total > 0) {
            int percent = (int) Math.min(100, done * 100 / total);
            builder.setProgress(100, percent, false);
            builder.setContentText(text + " — " + percent + "% (" + human(done) + " de ~" + human(total) + ")");
        } else {
            builder.setProgress(0, 0, true);
            builder.setContentText(text + " — " + human(done));
        }
        try { notifications.notify(id, builder.build()); } catch (Exception ignored) {}
    }

    private void notifyDone(int id, String title, String text) {
        if (notifications == null) return;
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(false)
            .setAutoCancel(true);
        try { notifications.notify(id, builder.build()); } catch (Exception ignored) {}
    }

    static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = -1;
        while (value >= 1024 && unit < units.length - 1) { value /= 1024; unit++; }
        return String.format("%.1f %s", value, units[unit]);
    }

    private long estimateSize(File dir) {
        long total = 0;
        File[] children = dir.listFiles();
        if (children == null) return 0;
        for (File child : children) {
            try {
                if (child.isDirectory() && !isSymlink(child)) total += estimateSize(child);
                else total += child.length();
            } catch (Exception ignored) {}
        }
        return total;
    }

    private boolean isSymlink(File file) {
        try {
            return !file.getCanonicalPath().equals(file.getAbsolutePath());
        } catch (Exception e) {
            return false;
        }
    }

    private List<String> tarCreateCommand(String outputPath) {
        List<String> cmd = new ArrayList<>();
        File gnuTar = prefixTar();
        if (gnuTar != null) {
            cmd.add(gnuTar.getAbsolutePath());
            cmd.add("--format=gnu");
            cmd.add("--numeric-owner");
            cmd.add("--xattrs");
            cmd.add("--acls");
            cmd.add("-cpf");
            cmd.add(outputPath);
        } else {
            cmd.add("/system/bin/toybox");
            cmd.add("tar");
            cmd.add("-cpf");
            cmd.add(outputPath);
        }
        cmd.add("home");
        cmd.add("usr");
        return cmd;
    }

    private String drainStderr(Process process) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (sb.length() < 2000) sb.append(line).append('\n');
            }
        } catch (Exception ignored) {}
        return sb.toString().trim();
    }

    /** Export home+usr to a local folder/file path or FTP folder/file URL. */
    public void exportBackup(String destination, Callback callback) {
        new Thread(() -> {
            String title = "Exportando backup do Termux";
            try {
                File files = filesDir();
                if (!new File(files, "usr").isDirectory())
                    throw new IOException("Pasta usr nao encontrada em " + files);
                notifyProgress(NOTIF_EXPORT, title, 0, -1, "Calculando tamanho");
                long estimate = estimateSize(new File(files, "home")) + estimateSize(new File(files, "usr"));

                long written;
                String finalDestination;
                if (FtpClient.isFtpUrl(destination)) {
                    try (FtpClient ftp = FtpClient.fromUrl(destination)) {
                        String remote = ftp.getPath();
                        if (!remote.toLowerCase().endsWith(".tar")) {
                            if (!remote.endsWith("/")) remote += "/";
                            remote += BACKUP_FILE_NAME;
                        }
                        finalDestination = "FTP " + remote;
                        ftp.connect();
                        Process process = new ProcessBuilder(tarCreateCommand("-"))
                            .directory(files).start();
                        StringBuilder stderr = new StringBuilder();
                        Thread errThread = new Thread(() -> stderr.append(drainStderr(process)));
                        errThread.start();
                        try (InputStream in = process.getInputStream()) {
                            written = ftp.upload(in, remote, estimate,
                                (done, total) -> notifyProgress(NOTIF_EXPORT, title, done, total, "Enviando " + BACKUP_FILE_NAME));
                        }
                        int exit = process.waitFor();
                        errThread.join(5000);
                        // GNU tar exit 1 = some files changed while reading; backup is still usable.
                        if (exit > 1 || written == 0)
                            throw new IOException("tar falhou (codigo " + exit + "): " + stderr);
                    }
                } else {
                    File dest = new File(destination.trim());
                    File outFile = destination.trim().toLowerCase().endsWith(".tar")
                        ? dest : new File(dest, BACKUP_FILE_NAME);
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs())
                        throw new IOException("Nao consegui criar a pasta " + parent);
                    finalDestination = outFile.getAbsolutePath();
                    Process process = new ProcessBuilder(tarCreateCommand(outFile.getAbsolutePath()))
                        .directory(files).start();
                    Thread watcher = new Thread(() -> {
                        while (process.isAlive()) {
                            notifyProgress(NOTIF_EXPORT, title, outFile.length(), estimate,
                                "Gerando " + BACKUP_FILE_NAME);
                            try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
                        }
                    });
                    watcher.start();
                    String stderr = drainStderr(process);
                    int exit = process.waitFor();
                    watcher.join(3000);
                    written = outFile.length();
                    if (exit > 1 || written == 0)
                        throw new IOException("tar falhou (codigo " + exit + "): " + stderr);
                }

                String message = "Backup exportado: " + finalDestination + " (" + human(written) + ")";
                notifyDone(NOTIF_EXPORT, "Backup exportado", message);
                callback.onDone(true, message);
            } catch (Exception e) {
                String message = "Falha ao exportar backup: " + e.getMessage();
                notifyDone(NOTIF_EXPORT, "Falha no backup", message);
                callback.onDone(false, message);
            }
        }, "termux-mod-export").start();
    }

    /** Import/restore a .tar from a local path or FTP URL into /data/data/com.termux/files. */
    public void importBackup(String source, Callback callback) {
        new Thread(() -> {
            String title = "Importando backup do Termux";
            File tarFile = null;
            boolean deleteAfter = false;
            try {
                if (FtpClient.isFtpUrl(source)) {
                    tarFile = new File(context.getCacheDir(), "TERMUX-COMPLETO-import.tar");
                    deleteAfter = true;
                    try (FtpClient ftp = FtpClient.fromUrl(source)) {
                        ftp.connect();
                        try (OutputStream out = new FileOutputStream(tarFile)) {
                            ftp.download(ftp.getPath(), out,
                                (done, total) -> notifyProgress(NOTIF_IMPORT, title, done, total, "Baixando backup"));
                        }
                    }
                } else {
                    tarFile = new File(source.trim());
                    if (!tarFile.isFile())
                        throw new IOException("Arquivo nao encontrado: " + tarFile.getAbsolutePath());
                }
                if (tarFile.length() == 0)
                    throw new IOException("Arquivo de backup vazio");

                // Validate that this looks like a Termux home/usr backup before overwriting.
                notifyProgress(NOTIF_IMPORT, title, 0, -1, "Conferindo o arquivo");
                long entryCount = validateAndCount(tarFile);

                callback.onBeforeExtract();

                File files = filesDir();
                if (!files.exists() && !files.mkdirs())
                    throw new IOException("Nao consegui criar " + files);

                notifyProgress(NOTIF_IMPORT, title, 0, entryCount, "Restaurando home e usr");
                Process process = new ProcessBuilder("/system/bin/toybox", "tar", "-xvpf",
                    tarFile.getAbsolutePath(), "-C", files.getAbsolutePath())
                    .redirectErrorStream(true).start();
                long extracted = 0;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        extracted++;
                        if (extracted % 200 == 0)
                            notifyProgress(NOTIF_IMPORT, title, extracted, entryCount,
                                "Restaurando (" + extracted + " arquivos)");
                    }
                }
                int exit = process.waitFor();
                if (exit != 0)
                    throw new IOException("toybox tar falhou ao restaurar (codigo " + exit + ")");

                File termuxInfo = new File(files, "usr/bin/termux-info");
                String message = "Backup restaurado em " + files.getAbsolutePath()
                    + " (" + extracted + " itens)"
                    + (termuxInfo.exists() ? ", usr/bin/termux-info presente." : ", AVISO: usr/bin/termux-info nao encontrado.");
                notifyDone(NOTIF_IMPORT, "Backup importado", message);
                callback.onDone(true, message);
            } catch (Exception e) {
                String message = "Falha ao importar backup: " + e.getMessage();
                notifyDone(NOTIF_IMPORT, "Falha no backup", message);
                callback.onDone(false, message);
            } finally {
                if (deleteAfter && tarFile != null) {
                    try { tarFile.delete(); } catch (Exception ignored) {}
                }
            }
        }, "termux-mod-import").start();
    }

    private long validateAndCount(File tarFile) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("/system/bin/toybox", "tar", "-tf", tarFile.getAbsolutePath())
            .redirectErrorStream(true).start();
        long count = 0;
        boolean hasUsr = false;
        boolean hasHome = false;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                count++;
                String entry = line.trim();
                if (entry.startsWith("./")) entry = entry.substring(2);
                if (entry.equals("usr") || entry.startsWith("usr/")) hasUsr = true;
                if (entry.equals("home") || entry.startsWith("home/")) hasHome = true;
            }
        }
        int exit = process.waitFor();
        if (exit != 0 || count == 0)
            throw new IOException("Arquivo nao e um tar valido (codigo " + exit + ")");
        if (!hasUsr && !hasHome)
            throw new IOException("Tar sem pastas home/usr na raiz; nao parece backup do Termux");
        return count;
    }
}
