package com.freemilk.wifidrop;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * Dossiers de réception : Téléchargements/WiFi Drop (visible dans le gestionnaire de fichiers)
 * ou le dossier privé de l'application.
 */
public final class Storage {

    public static final String PREFS = "wifidrop";
    public static final String KEY_PUBLIC = "public_storage";
    public static final String FOLDER = "WiFi Drop";

    private Storage() {
    }

    public static boolean wantsPublic(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_PUBLIC, true);
    }

    public static void setWantsPublic(Context context, boolean value) {
        SharedPreferences.Editor editor =
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        editor.putBoolean(KEY_PUBLIC, value);
        editor.apply();
    }

    public static boolean canWritePublic(Context context) {
        if (Build.VERSION.SDK_INT >= 29 || Build.VERSION.SDK_INT < 23) {
            return true;
        }
        return context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static File privateDir(Context context) {
        File base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (base == null) {
            base = context.getFilesDir();
        }
        File dir = new File(base, "Received");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public static File publicDir(Context context) {
        try {
            File downloads =
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (downloads == null) {
                return null;
            }
            File dir = new File(downloads, FOLDER);
            if (!dir.exists() && !dir.mkdirs()) {
                return null;
            }
            return canWrite(dir) ? dir : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static File dir(Context context) {
        if (wantsPublic(context) && canWritePublic(context)) {
            File pub = publicDir(context);
            if (pub != null) {
                return pub;
            }
        }
        return privateDir(context);
    }

    /** Déplace les fichiers restés dans le dossier privé vers Téléchargements. */
    public static void migrate(Context context) {
        File from = privateDir(context);
        File to = dir(context);
        if (from.getAbsolutePath().equals(to.getAbsolutePath())) {
            return;
        }
        File[] files = from.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (!file.isFile() || file.getName().startsWith(".")) {
                continue;
            }
            File target = new File(to, file.getName());
            if (target.exists()) {
                if (target.length() == file.length()) {
                    file.delete();
                }
                continue;
            }
            if (!file.renameTo(target)) {
                copy(file, target);
                file.delete();
            }
        }
    }

    private static void copy(File from, File to) {
        try (FileInputStream in = new FileInputStream(from);
             FileOutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean canWrite(File dir) {
        try {
            File probe = new File(dir, ".probe-" + System.nanoTime());
            if (probe.createNewFile()) {
                probe.delete();
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
