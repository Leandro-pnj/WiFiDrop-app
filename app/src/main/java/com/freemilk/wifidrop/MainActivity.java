package com.freemilk.wifidrop;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.common.BitMatrix;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements WebServer.Listener {

    private static final int FIRST_PORT = 8080;
    private static final int PORT_ATTEMPTS = 16;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final FileAdapter adapter = new FileAdapter();

    private File storageDir;
    private WebServer server;
    private String baseUrl;
    private File pendingInstall;

    private TextView urlView;
    private TextView statusView;
    private ImageView qrView;
    private TextView emptyView;
    private ListView listView;
    private CheckBox publicBox;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateAddress();
            refreshFiles();
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        urlView = findViewById(R.id.url);
        statusView = findViewById(R.id.status);
        qrView = findViewById(R.id.qr);
        emptyView = findViewById(R.id.empty);
        listView = findViewById(R.id.list);

        if (Storage.wantsPublic(this)) {
            Storage.migrate(this);
        }
        storageDir = Storage.dir(this);

        publicBox = findViewById(R.id.public_storage);
        publicBox.setChecked(Storage.wantsPublic(this));
        publicBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Storage.setWantsPublic(this, isChecked);
            applyStorage();
            maybeAskPermission();
        });

        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) ->
                openFile(adapter.getItem(position)));
        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            showOptions(adapter.getItem(position));
            return true;
        });
        findViewById(R.id.copy).setOnClickListener(v -> copyAddress());

        startServer();
        maybeAskPermission();
    }

    private void maybeAskPermission() {
        if (Storage.wantsPublic(this) && !Storage.canWritePublic(this)
                && Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT < 29) {
            requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 1) {
            applyStorage();
        }
    }

    private void applyStorage() {
        if (Storage.wantsPublic(this)) {
            Storage.migrate(this);
        }
        storageDir = Storage.dir(this);
        if (server != null) {
            server.setDir(storageDir);
        }
        refreshFiles();
    }

    private void startServer() {
        server = new WebServer(storageDir, loadIndex(), this);
        try {
            int port = server.start(FIRST_PORT, PORT_ATTEMPTS);
            statusView.setText(getString(R.string.ready, port));
        } catch (Exception e) {
            statusView.setText(getString(R.string.port_error, String.valueOf(e.getMessage())));
        }
    }

    private byte[] loadIndex() {
        try (InputStream in = getAssets().open("index.html")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (Exception e) {
            return "<!doctype html><meta charset=utf-8><h1>WiFi Drop</h1><p>Page indisponible.</p>"
                    .getBytes(UTF8);
        }
    }

    private void updateAddress() {
        String ip = findLocalIp();
        int port = server != null ? server.getPort() : -1;
        String url = (ip != null && port > 0) ? "http://" + ip + ":" + port : null;
        if (url == null) {
            if (baseUrl != null) {
                baseUrl = null;
                urlView.setText(R.string.starting);
                qrView.setImageDrawable(null);
            }
            if (ip == null) {
                statusView.setText(R.string.no_wifi);
            }
            return;
        }
        if (!url.equals(baseUrl)) {
            baseUrl = url;
            urlView.setText(url);
            qrView.setImageBitmap(makeQr(url, 480));
            statusView.setText(getString(R.string.ready, port));
        }
    }

    private void copyAddress() {
        if (baseUrl == null) {
            return;
        }
        ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) {
            manager.setPrimaryClip(ClipData.newPlainText("WiFi Drop", baseUrl));
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshFiles() {
        List<File> files = new ArrayList<>();
        File[] list = storageDir.listFiles();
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
        adapter.setItems(files);
        emptyView.setVisibility(files.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void showOptions(final File file) {
        String[] options = {
                getString(R.string.open),
                getString(R.string.share),
                getString(R.string.delete)
        };
        new AlertDialog.Builder(this)
                .setTitle(file.getName())
                .setItems(options, (dialog, which) -> {
                    if (which == 0) {
                        openFile(file);
                    } else if (which == 1) {
                        shareFile(file);
                    } else {
                        confirmDelete(file);
                    }
                })
                .show();
    }

    private void confirmDelete(final File file) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.delete_title)
                .setMessage(getString(R.string.delete_msg, file.getName()))
                .setPositiveButton(R.string.delete, (dialog, which) -> {
                    if (file.delete()) {
                        Toast.makeText(this, R.string.deleted, Toast.LENGTH_SHORT).show();
                    }
                    refreshFiles();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private boolean canInstall() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || getPackageManager().canRequestPackageInstalls();
    }

    private void openFile(final File file) {
        boolean apk = file.getName().toLowerCase(Locale.ROOT).endsWith(".apk");
        if (apk && !canInstall()) {
            pendingInstall = file;
            new AlertDialog.Builder(this)
                    .setTitle(R.string.allow_title)
                    .setMessage(R.string.allow_msg)
                    .setPositiveButton(R.string.settings, (dialog, which) -> {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName()));
                        try {
                            startActivity(intent);
                        } catch (Exception e) {
                            Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
                        }
                    })
                    .setNegativeButton(R.string.later, (dialog, which) -> pendingInstall = null)
                    .show();
            return;
        }
        Uri uri = uriFor(file);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, apk ? "application/vnd.android.package-archive" : guessType(file.getName()));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
            return;
        } catch (ActivityNotFoundException e) {
            // certains anciens Android n'acceptent que ACTION_INSTALL_PACKAGE
        }
        if (apk) {
            try {
                Intent install = new Intent(Intent.ACTION_INSTALL_PACKAGE, uri);
                install.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true);
                install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(install);
                return;
            } catch (ActivityNotFoundException ignored) {
            }
        }
        Toast.makeText(this, R.string.no_installer, Toast.LENGTH_SHORT).show();
    }

    private Uri uriFor(File file) {
        // Avant Android 7.0, l'installeur n'ouvre un APK qu'avec une URI fichier
        if (Build.VERSION.SDK_INT >= 24) {
            return ReceivedFileProvider.uriFor(this, file.getName());
        }
        return Uri.fromFile(file);
    }

    private void shareFile(final File file) {
        Uri uri = uriFor(file);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType(guessType(file.getName()));
        intent.putExtra(Intent.EXTRA_STREAM, uri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.share)));
        } catch (Exception e) {
            Toast.makeText(this, R.string.no_installer, Toast.LENGTH_SHORT).show();
        }
    }

    private String guessType(String name) {
        String ext = MimeTypeMap.getFileExtensionFromUrl(name.replace(" ", "%20"));
        if (ext != null && !ext.isEmpty()) {
            String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.ROOT));
            if (type != null) {
                return type;
            }
        }
        return "application/octet-stream";
    }

    private Bitmap makeQr(String text, int size) {
        try {
            BitMatrix matrix = new MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, size, size);
            int width = matrix.getWidth();
            int height = matrix.getHeight();
            int[] pixels = new int[width * height];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    pixels[y * width + x] = matrix.get(x, y) ? 0xFF0E1116 : 0xFFFFFFFF;
                }
            }
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height);
            return bitmap;
        } catch (Exception e) {
            return null;
        }
    }

    private String findLocalIp() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                        String name = ni.getName() == null ? "" : ni.getName();
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")
                                || name.startsWith("eth")) {
                            return address.getHostAddress();
                        }
                        if (fallback == null) {
                            fallback = address.getHostAddress();
                        }
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public void onFilesChanged() {
        handler.post(this::refreshFiles);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
        if (pendingInstall != null && canInstall()) {
            File file = pendingInstall;
            pendingInstall = null;
            openFile(file);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(ticker);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(ticker);
        if (server != null) {
            server.stop();
        }
        super.onDestroy();
    }

    private class FileAdapter extends BaseAdapter {

        private final List<File> items = new ArrayList<>();
        private final SimpleDateFormat dateFormat = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault());

        void setItems(List<File> files) {
            if (items.size() == files.size()) {
                boolean same = true;
                for (int i = 0; i < files.size(); i++) {
                    if (!items.get(i).getName().equals(files.get(i).getName())
                            || items.get(i).length() != files.get(i).length()) {
                        same = false;
                        break;
                    }
                }
                if (same) {
                    return;
                }
            }
            items.clear();
            items.addAll(files);
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public File getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View view = convertView;
            if (view == null) {
                view = LayoutInflater.from(MainActivity.this)
                        .inflate(R.layout.item_file, parent, false);
            }
            File file = items.get(position);
            TextView nameView = view.findViewById(R.id.file_name);
            TextView metaView = view.findViewById(R.id.file_meta);
            nameView.setText(file.getName());
            String meta = Formatter.formatShortFileSize(MainActivity.this, file.length())
                    + " · " + dateFormat.format(new Date(file.lastModified()));
            if (file.getName().toLowerCase(Locale.ROOT).endsWith(".apk")) {
                meta = "APK · " + meta;
            }
            metaView.setText(meta);
            return view;
        }
    }
}
