package com.votertottho.app;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.PackageInfo;
import android.media.MediaScannerConnection;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.speech.RecognizerIntent;
import android.util.Base64;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final String HOST = "votertottho.seba-shoyan.workers.dev";
    private static final String TARGET_URL = "https://" + HOST + "/";
    private static final String OFFLINE_URL = "file:///android_asset/offline.html";
    private static final int BG = 0xFF0B4F3A;
    private static final int REQ_FILE = 1001;
    private static final int REQ_PERM = 1002;
    private static final int REQ_VOICE = 1003;
    private static final int REQ_NOTI = 1004;

    private WebView webView;
    private SwipeRefreshLayout swipe;
    private volatile boolean pullAllowed = true;
    private ValueCallback<Uri[]> filePathCallback;
    private String injectJs = "";
    private long lastBack = 0;

    @SuppressWarnings("deprecation")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                l = i.left; t = i.top; r = i.right; b = i.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, b);
            return insets;
        });

        webView = new WebView(this);
        swipe = new SwipeRefreshLayout(this);
        swipe.addView(webView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        swipe.setColorSchemeColors(BG);
        swipe.setOnRefreshListener(this::refreshPage);
        swipe.setOnChildScrollUpCallback((parent, child) ->
                !pullAllowed || (webView != null && webView.getScrollY() > 0));
        root.addView(swipe, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        injectJs = readAsset("inject.js");

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        s.setAllowFileAccess(false);
        s.setSupportMultipleWindows(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setUserAgentString(s.getUserAgentString() + " VoterTotthoApp/1.0");

        CookieManager.getInstance().setAcceptCookie(true);

        webView.addJavascriptInterface(new Bridge(), "AndroidApp");
        webView.setWebViewClient(new AppClient());
        webView.setWebChromeClient(new AppChrome());
        webView.setDownloadListener((url, userAgent, contentDisposition, mime, len) ->
                handleDownload(url, userAgent, contentDisposition, mime));

        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
        }

        PushService.ensureChannel(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTI);
        }
        fetchFcmToken();

        applyCacheMode();
        if (savedInstanceState != null && webView.restoreState(savedInstanceState) != null) {
            // restored
        } else {
            webView.loadUrl(TARGET_URL);
        }
    }

    // ---------------------------------------------------------------- Push (FCM)
    private void fetchFcmToken() {
        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().getToken()
                    .addOnSuccessListener(tok -> {
                        if (tok == null || tok.isEmpty()) return;
                        PushService.saveToken(this, tok);
                        sendTokenToWeb(tok);
                    });
        } catch (Throwable ignored) {
            // google-services.json না থাকলে এখানে আসবে; অ্যাপ স্বাভাবিক চলবে
        }
    }

    private void sendTokenToWeb(final String tok) {
        runOnUiThread(() -> {
            if (webView == null) return;
            String safe = tok.replace("\\", "").replace("'", "");
            webView.evaluateJavascript("window.onFcmToken&&window.onFcmToken('" + safe + "')", null);
        });
    }

    // ---------------------------------------------------------------- WebViewClient
    private class AppClient extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            String sc = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (sc.equals("file") || sc.equals("about") || sc.equals("blob")
                    || sc.equals("data") || sc.equals("javascript")) {
                return false;
            }
            if ((sc.equals("http") || sc.equals("https")) && HOST.equalsIgnoreCase(u.getHost())) {
                return false;
            }
            openExternalUi(u.toString());
            return true;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (swipe != null) swipe.setRefreshing(false);
            if (url != null && url.startsWith("https://" + HOST) && !injectJs.isEmpty()) {
                view.evaluateJavascript(injectJs, null);
            }
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) {
                if (swipe != null) swipe.setRefreshing(false);
                view.loadUrl(OFFLINE_URL);
            }
        }
    }

    // ---------------------------------------------------------------- File chooser
    private class AppChrome extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb,
                                         FileChooserParams params) {
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(null);
            }
            filePathCallback = cb;
            try {
                // params.createIntent() ".csv"-এর মতো accept-কে MIME ধরে নিতে পারে, তখন ফাইল বাছা যায় না
                boolean imagesOnly = true;
                for (String a : params.getAcceptTypes()) {
                    if (a == null || !a.startsWith("image/")) imagesOnly = false;
                }
                if (params.getAcceptTypes().length == 0) imagesOnly = false;
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType(imagesOnly ? "image/*" : "*/*");
                pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                        params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                startActivityForResult(Intent.createChooser(pick, "ফাইল বাছুন"), REQ_FILE);
            } catch (Exception e) {
                filePathCallback = null;
                toastUi("ফাইল বাছাই খোলা যায়নি");
                return false;
            }
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VOICE) {
            if (resultCode == RESULT_OK && data != null && webView != null) {
                ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (r != null && !r.isEmpty()) {
                    webView.evaluateJavascript("window.__vtVoice&&window.__vtVoice("
                            + JSONObject.quote(r.get(0)) + ")", null);
                }
            }
            return;
        }
        if (requestCode == REQ_FILE && filePathCallback != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null && clip.getItemCount() > 0) {
                    result = new Uri[clip.getItemCount()];
                    for (int i = 0; i < result.length; i++) result[i] = clip.getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(result);
            filePathCallback = null;
        }
    }

    // ---------------------------------------------------------------- Downloads
    private void handleDownload(String url, String userAgent, String contentDisposition, String mime) {
        String name = URLUtil.guessFileName(url, contentDisposition, mime);
        if (url.startsWith("blob:")) {
            webView.post(() -> webView.evaluateJavascript(
                    "window.__vtSaveUrl&&window.__vtSaveUrl(" + JSONObject.quote(url) + ","
                            + JSONObject.quote(name) + ")", null));
        } else if (url.startsWith("data:")) {
            new Thread(() -> {
                try {
                    int comma = url.indexOf(',');
                    String head = url.substring(5, comma);
                    String body = url.substring(comma + 1);
                    String m = head.split(";")[0];
                    byte[] bytes = head.contains(";base64")
                            ? Base64.decode(body, Base64.DEFAULT)
                            : Uri.decode(body).getBytes("UTF-8");
                    String where = saveToDownloads(name, m, bytes);
                    toastUi("✅ ডাউনলোড হয়েছে: " + where);
                } catch (Throwable t) {
                    toastUi("ফাইল সেভ করা যায়নি");
                }
            }).start();
        } else if (url.startsWith("http")) {
            try {
                DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                r.setMimeType(mime);
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null) r.addRequestHeader("Cookie", cookie);
                if (userAgent != null) r.addRequestHeader("User-Agent", userAgent);
                r.setNotificationVisibility(
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                ((DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE)).enqueue(r);
                toastUi("ডাউনলোড শুরু হয়েছে…");
            } catch (Exception e) {
                openExternalUi(url);
            }
        }
    }

    private String saveToDownloads(String rawName, String mime, byte[] data) throws IOException {
        String name = cleanName(rawName);
        if (mime == null || mime.isEmpty()) mime = "application/octet-stream";

        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("insert failed");
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new IOException("stream null");
                os.write(data);
            }
            return "Downloads/" + name;
        }

        File dir;
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        } else {
            dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        }
        if (dir == null) throw new IOException("no dir");
        dir.mkdirs();
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        File f = new File(dir, name);
        int n = 1;
        while (f.exists()) { f = new File(dir, base + " (" + n + ")" + ext); n++; }
        try (FileOutputStream os = new FileOutputStream(f)) {
            os.write(data);
        }
        MediaScannerConnection.scanFile(this, new String[]{f.getAbsolutePath()},
                new String[]{mime}, null);
        return "Downloads/" + f.getName();
    }

    private static String cleanName(String n) {
        if (n == null) n = "";
        n = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        return n.isEmpty() ? "file" : n;
    }

    // ---------------------------------------------------------------- Helpers
    private boolean isOnline() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true;
        }
    }

    private void applyCacheMode() {
        webView.getSettings().setCacheMode(isOnline()
                ? WebSettings.LOAD_DEFAULT : WebSettings.LOAD_CACHE_ELSE_NETWORK);
    }

    private void refreshPage() {
        applyCacheMode();
        String cur = webView.getUrl();
        if (cur == null || cur.startsWith("file:///android_asset")) {
            webView.loadUrl(TARGET_URL);
        } else {
            webView.reload();
        }
    }

    private void toastUi(final String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
    }

    private void openExternalUi(final String url) {
        runOnUiThread(() -> {
            try {
                Uri u = Uri.parse(url);
                String sc = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
                if (!(sc.equals("http") || sc.equals("https") || sc.equals("tel")
                        || sc.equals("mailto") || sc.equals("sms") || sc.equals("whatsapp")
                        || sc.equals("fb") || sc.equals("market"))) {
                    return;
                }
                Intent i = new Intent(Intent.ACTION_VIEW, u);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (ActivityNotFoundException e) {
                toastUi("খোলার মতো অ্যাপ পাওয়া যায়নি");
            } catch (Exception ignored) {
            }
        });
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            return out.toString("UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- JS Bridge
    private class Bridge {
        @JavascriptInterface
        public boolean isApp() { return true; }

        @JavascriptInterface
        public String getFcmToken() { return PushService.getToken(MainActivity.this); }

        @JavascriptInterface
        public void toast(String msg) { toastUi(msg); }

        @JavascriptInterface
        public void retry() {
            runOnUiThread(() -> {
                applyCacheMode();
                webView.loadUrl(TARGET_URL);
            });
        }

        @JavascriptInterface
        public void setPullRefresh(boolean on) { pullAllowed = on; }

        @SuppressWarnings("deprecation")
        @JavascriptInterface
        public int versionCode() {
            try {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                return Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
            } catch (Exception e) {
                return 0;
            }
        }

        @JavascriptInterface
        public void printPage() {
            runOnUiThread(() -> {
                try {
                    PrintManager pm = (PrintManager) MainActivity.this.getSystemService(Context.PRINT_SERVICE);
                    pm.print("VoterTottho", webView.createPrintDocumentAdapter("VoterTottho"),
                            new PrintAttributes.Builder()
                                    .setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
                } catch (Exception e) {
                    toastUi("প্রিন্ট খোলা যায়নি");
                }
            });
        }

        @JavascriptInterface
        public void startVoice() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-BD");
                    i.putExtra(RecognizerIntent.EXTRA_PROMPT, "ভোটারের নাম বলুন");
                    startActivityForResult(i, REQ_VOICE);
                } catch (Exception e) {
                    toastUi("এই ফোনে ভয়েস সার্চ চালু নেই। Google অ্যাপ আপডেট করুন।");
                }
            });
        }

        @JavascriptInterface
        public void openExternal(String url) { openExternalUi(url); }

        @JavascriptInterface
        public void copyText(final String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("text", text));
                    if (Build.VERSION.SDK_INT < 33) toastUi("কপি হয়েছে");
                }
            });
        }

        @JavascriptInterface
        public void saveFile(String name, String mime, String b64) {
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                String where = saveToDownloads(name, mime, data);
                toastUi("✅ ডাউনলোড হয়েছে: " + where);
            } catch (Throwable t) {
                toastUi("ফাইল সেভ করা যায়নি");
            }
        }

        @JavascriptInterface
        public void shareText(final String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                try {
                    startActivity(Intent.createChooser(i, "শেয়ার করুন"));
                } catch (Exception e) {
                    toastUi("শেয়ার করা যায়নি");
                }
            });
        }

        @JavascriptInterface
        public void shareFile(String name, String mime, String b64, String text) {
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                File dir = new File(getCacheDir(), "shared");
                File[] old = dir.listFiles();
                if (old != null) for (File o : old) o.delete();
                dir.mkdirs();
                File f = new File(dir, cleanName(name));
                try (FileOutputStream os = new FileOutputStream(f)) {
                    os.write(data);
                }
                final Uri uri = FileProvider.getUriForFile(
                        MainActivity.this, getPackageName() + ".fileprovider", f);
                final String m = (mime == null || mime.isEmpty()) ? "*/*" : mime;
                final String caption = text == null ? "" : text;
                runOnUiThread(() -> {
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType(m);
                    i.putExtra(Intent.EXTRA_STREAM, uri);
                    if (!caption.isEmpty()) i.putExtra(Intent.EXTRA_TEXT, caption);
                    i.setClipData(ClipData.newRawUri("", uri));
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        startActivity(Intent.createChooser(i, "শেয়ার করুন"));
                    } catch (Exception e) {
                        toastUi("শেয়ার করা যায়নি");
                    }
                });
            } catch (Throwable t) {
                toastUi("শেয়ার করা যায়নি");
            }
        }
    }

    // ---------------------------------------------------------------- Lifecycle
    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (webView != null) webView.saveState(out);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
        String saved = PushService.getToken(this);
        if (!saved.isEmpty()) sendTokenToWeb(saved);
    }

    @Override
    protected void onDestroy() {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        String cur = webView == null ? null : webView.getUrl();
        boolean onOffline = cur != null && cur.startsWith("file:///android_asset");
        if (webView != null && !onOffline && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBack < 2000) {
            super.onBackPressed();
        } else {
            lastBack = now;
            toastUi("বের হতে আবার চাপুন");
        }
    }
}
