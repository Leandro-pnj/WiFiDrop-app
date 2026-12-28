package com.freemilk.wifidrop;

import android.content.Context;
import android.os.Environment;

import java.io.File;

/** Dossier où sont enregistrés les fichiers reçus. */
public final class Storage {

    private Storage() {
    }

    public static File dir(Context context) {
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
}
