package kr.uonlab.skpviewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.provider.Settings;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.InputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.provider.MediaStore;
import java.util.HashMap;
import java.util.Map;

/**
 * SKP Viewer: 뷰어 화면(HTML)을 앱 안에 넣어 두고 인터넷 없이 보여줍니다.
 * 앱 안의 파일은 https://appassets.androidplatform.net/ 주소로 내보내서
 * 브라우저와 똑같이 저장(최근 파일, 장면 메모)과 변환이 돌아가게 합니다.
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String START = "https://" + HOST + "/index.html";
    private static final int PICK = 41;

    private FrameLayout root;
    private WebView web;
    private ValueCallback<Uri[]> pickCallback;
    private long lastBack = 0;

    // 다른 앱(카톡, 내 파일)에서 넘겨받은 파일
    private volatile Uri incomingUri;
    private volatile String incomingName = "";
    private volatile long incomingSize = 0;
    private volatile boolean incomingPending = false;

    /** 화면(JS)에서 부르는 기능 */
    public class Bridge {
        @JavascriptInterface
        public boolean hasIncoming() {
            boolean p = incomingPending;
            incomingPending = false;
            return p && incomingUri != null;
        }

        @JavascriptInterface
        public String incomingName() {
            return incomingName == null ? "" : incomingName;
        }

        @JavascriptInterface
        public String incomingModified() {
            return String.valueOf(incomingSize);
        }

        /** 휴대폰 전체에서 .skp 를 찾아도 되는지 */
        @JavascriptInterface
        public boolean canScan() {
            return scanAllowed();
        }

        /** 허용 화면 띄우기 (처음 한 번) */
        @JavascriptInterface
        public void askScan() {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= 30) {
                        startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
                    } else {
                        requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, 7);
                    }
                } catch (Exception e) {
                    try { startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); } catch (Exception ignored) { }
                }
            });
        }

        /** 뒤에서 찾고, 다 찾으면 화면에 넘겨줍니다 (화면이 멈추지 않게) */
        @JavascriptInterface
        public void listSkpAsync() {
            new Thread(() -> {
                String json = listSkp();
                String q = JSONObject.quote(json);
                runOnUiThread(() -> {
                    if (web != null) web.evaluateJavascript("window.onSkpList&&window.onSkpList(" + q + ")", null);
                });
            }).start();
        }

        /** 휴대폰에 있는 .skp 목록 (최근 것 먼저) */
        @JavascriptInterface
        public String listSkp() {
            JSONArray out = new JSONArray();
            if (!scanAllowed()) return out.toString();
            List<File> found = new ArrayList<>();
            HashSet<String> seen = new HashSet<>();
            // 1) 휴대폰 파일 목록(MediaStore)에서 빠르게
            try (Cursor c = getContentResolver().query(MediaStore.Files.getContentUri("external"),
                    new String[]{MediaStore.Files.FileColumns.DATA},
                    MediaStore.Files.FileColumns.DATA + " LIKE ?", new String[]{"%.skp"}, null)) {
                while (c != null && c.moveToNext()) {
                    String d = c.getString(0);
                    if (d == null) continue;
                    File f = new File(d);
                    if (f.isFile() && seen.add(f.getAbsolutePath())) found.add(f);
                }
            } catch (Exception ignored) { }
            // 2) 목록에 아직 안 잡힌 파일까지 폴더를 직접 훑기
            walk(Environment.getExternalStorageDirectory(), 0, found, seen, new int[]{0});
            found.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            String root = Environment.getExternalStorageDirectory().getAbsolutePath();
            for (File f : found) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("path", f.getAbsolutePath());
                    o.put("name", f.getName());
                    o.put("size", f.length());
                    o.put("mod", f.lastModified());
                    String dir = f.getParent() == null ? "" : f.getParent();
                    if (dir.startsWith(root)) dir = dir.substring(root.length());
                    o.put("dir", dir.isEmpty() ? "/" : dir);
                    out.put(o);
                } catch (Exception ignored) { }
            }
            return out.toString();
        }

        /** 캡처 사진을 갤러리(사진/SKP Viewer)에 저장 */
        @JavascriptInterface
        public boolean saveImage(String b64, String name) {
            return saveToGallery(b64, name) != null;
        }

        /** 캡처 사진을 클립보드에 넣기 (갤러리에는 안 남습니다) */
        @JavascriptInterface
        public boolean copyImage(String b64, String name) {
            try {
                File d = ShotProvider.dir(MainActivity.this);
                File[] old = d.listFiles();
                if (old != null) for (File o : old) o.delete();   // 지난 캡처는 지웁니다
                File f = new File(d, name.replaceAll("[^\\w.\\-가-힣]", "_"));
                try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) {
                    os.write(android.util.Base64.decode(b64, android.util.Base64.DEFAULT));
                }
                Uri u = Uri.parse("content://" + ShotProvider.AUTH + "/" + Uri.encode(f.getName()));
                final android.content.ClipData clip = android.content.ClipData.newUri(getContentResolver(), "SKP Viewer 캡처", u);
                runOnUiThread(() -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(clip);
                });
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /** 캡처 사진을 저장하고 카톡 등으로 보내기 */
        @JavascriptInterface
        public void shareImage(String b64, String name) {
            Uri u = saveToGallery(b64, name);
            runOnUiThread(() -> {
                if (u == null) { Toast.makeText(MainActivity.this, "사진을 만들 수 없습니다.", Toast.LENGTH_LONG).show(); return; }
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("image/jpeg");
                i.putExtra(Intent.EXTRA_STREAM, u);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(i, "공유"));
            });
        }

        /** 글(측정 기록)을 카톡 등으로 보내기 */
        @JavascriptInterface
        public void shareText(String text, String title) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_SUBJECT, title);
                i.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(i, "공유"));
            });
        }

        @JavascriptInterface
        public void checkUpdateNow() { runOnUiThread(() -> checkUpdate(true)); }

        @JavascriptInterface
        public String version() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "1.0";
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#F2F1F5"));
        if (Build.VERSION.SDK_INT >= 23) {
            getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        root = new FrameLayout(this);
        setContentView(root);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // 도면 보는 동안 화면이 꺼지지 않게
        takeIntent(getIntent());
        makeWebView();
        checkUpdate();
    }

    // ---------------- 자동 업데이트 ----------------
    // 깃허브에 새 버전이 올라와 있으면 알려 주고, 누르면 받아서 바로 설치 화면을 띄웁니다.
    private static final String LATEST = "https://api.github.com/repos/parkhansol0419-ux/skp-viewer/releases/latest";
    private long updateDownloadId = -1;
    private BroadcastReceiver doneReceiver;

    private int myBuild() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; // "1.N"
            return Integer.parseInt(v.substring(v.lastIndexOf('.') + 1));
        } catch (Exception e) {
            return 0;
        }
    }

    private void checkUpdate() { checkUpdate(false); }
    private void checkUpdate(boolean manual) {
        if (manual) Toast.makeText(this, "업데이트 확인 중...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(LATEST).openConnection();
                c.setConnectTimeout(6000);
                c.setReadTimeout(8000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                if (c.getResponseCode() != 200) { if (manual) runOnUiThread(() -> Toast.makeText(MainActivity.this, "업데이트를 확인할 수 없습니다. 인터넷 연결을 확인하세요.", Toast.LENGTH_LONG).show()); return; }
                InputStream in = c.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
                JSONObject j = new JSONObject(bo.toString("UTF-8"));
                String tag = j.optString("tag_name", "");           // "v1.N"
                int latest = Integer.parseInt(tag.substring(tag.lastIndexOf('.') + 1));
                if (latest <= myBuild()) { if (manual) runOnUiThread(() -> Toast.makeText(MainActivity.this, "최신 버전입니다. (1." + myBuild() + ")", Toast.LENGTH_LONG).show()); return; }
                SharedPreferences sp = getSharedPreferences("update", MODE_PRIVATE);
                if (!manual && sp.getInt("skipped", 0) == latest && System.currentTimeMillis() - sp.getLong("skippedAt", 0) < 24L * 3600 * 1000) return;
                String url = null;
                JSONArray as = j.optJSONArray("assets");
                for (int i = 0; as != null && i < as.length(); i++) {
                    JSONObject a = as.getJSONObject(i);
                    if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url");
                }
                if (url == null) return;
                final String apk = url;
                final int ver = latest;
                runOnUiThread(() -> askUpdate(ver, apk));
            } catch (Exception e) {
                if (manual) runOnUiThread(() -> Toast.makeText(MainActivity.this, "업데이트를 확인할 수 없습니다. 인터넷 연결을 확인하세요.", Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private void askUpdate(int ver, String apk) {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
            .setTitle("업데이트 사용 가능")
            .setMessage("SKP Viewer 1." + ver + " 버전을 설치할 수 있습니다. 지금 업데이트할까요?\n저장한 장면과 최근 파일은 그대로 유지됩니다.")
            .setPositiveButton("업데이트", (d, w) -> downloadUpdate(ver, apk))
            .setNegativeButton("나중에", (d, w) -> getSharedPreferences("update", MODE_PRIVATE).edit()
                .putInt("skipped", ver).putLong("skippedAt", System.currentTimeMillis()).apply())
            .show();
    }

    private void downloadUpdate(int ver, String apk) {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "'이 출처 허용'을 켠 후 뒤로 가기를 누르면 업데이트가 계속됩니다.", Toast.LENGTH_LONG).show();
            pendingVer = ver;
            pendingApk = apk;
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        try {
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(apk));
            r.setTitle("SKP Viewer 1." + ver);
            r.setDescription("업데이트 다운로드 중");
            r.setMimeType("application/vnd.android.package-archive");
            r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE);
            r.setDestinationInExternalFilesDir(this, null, "SKP-Viewer-1." + ver + ".apk");
            if (doneReceiver == null) {
                doneReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context ctx, Intent it) {
                        long id = it.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                        if (id != updateDownloadId) return;
                        Uri file = dm.getUriForDownloadedFile(id);
                        if (file == null) {
                            Toast.makeText(MainActivity.this, "업데이트를 다운로드할 수 없습니다. 인터넷 연결을 확인하세요.", Toast.LENGTH_LONG).show();
                            return;
                        }
                        Intent install = new Intent(Intent.ACTION_VIEW);
                        install.setDataAndType(file, "application/vnd.android.package-archive");
                        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        try { startActivity(install); } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "알림창에서 다운로드한 파일을 눌러 설치하세요.", Toast.LENGTH_LONG).show();
                        }
                    }
                };
                IntentFilter f = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(doneReceiver, f, Context.RECEIVER_EXPORTED);
                else registerReceiver(doneReceiver, f);
            }
            updateDownloadId = dm.enqueue(r);
            Toast.makeText(this, "업데이트를 다운로드하는 중입니다. 완료되면 설치 화면이 표시됩니다.", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(apk)));  // 안 되면 브라우저로 받기
        }
    }

    private int pendingVer = 0;
    private String pendingApk = null;

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.evaluateJavascript("window.onAppResume&&window.onAppResume()", null);
        if (pendingApk != null && (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls())) {
            String a = pendingApk;
            pendingApk = null;
            downloadUpdate(pendingVer, a);
        }
    }

    @Override
    protected void onDestroy() {
        if (doneReceiver != null) {
            try { unregisterReceiver(doneReceiver); } catch (Exception ignored) { }
        }
        super.onDestroy();
    }

    private void makeWebView() {
        web = new WebView(this);
        web.setBackgroundColor(Color.WHITE);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);
        s.setSupportZoom(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (!HOST.equals(u.getHost())) return null;
                String path = u.getPath();
                if (path == null || path.equals("/")) path = "/index.html";
                if (path.startsWith("/incoming/file")) return incomingResponse();
                if (path.startsWith("/local/file")) return localResponse(u);
                return assetResponse(path);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));  // 바깥 링크는 브라우저로
                } catch (ActivityNotFoundException ignored) { }
                return true;
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // 큰 도면에서 메모리가 모자라 화면이 꺼지면 앱은 살려 두고 화면만 다시 띄웁니다
                root.removeView(web);
                web.destroy();
                web = null;
                Toast.makeText(MainActivity.this, "메모리가 부족해 화면을 다시 열었습니다.", Toast.LENGTH_LONG).show();
                makeWebView();
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (pickCallback != null) pickCallback.onReceiveValue(null);
                pickCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "도면 파일 선택"), PICK);
                } catch (ActivityNotFoundException e) {
                    pickCallback = null;
                    return false;
                }
                return true;
            }
        });

        root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        web.loadUrl(START);
    }

    private WebResourceResponse assetResponse(String path) {
        try {
            String clean = path.replace("..", "");
            InputStream in = getAssets().open("www" + clean);
            Map<String, String> h = new HashMap<>();
            h.put("Access-Control-Allow-Origin", "*");
            h.put("Cache-Control", "no-cache");
            return new WebResourceResponse(mime(clean), mime(clean).startsWith("text") || clean.endsWith(".js") ? "utf-8" : null, 200, "OK", h, in);
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(), null);
        }
    }

    private Uri saveToGallery(String b64, String name) {
        try {
            byte[] data = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
            android.content.ContentValues v = new android.content.ContentValues();
            v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= 29) {
                v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SKP Viewer");
                v.put(MediaStore.Images.Media.IS_PENDING, 1);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "SKP Viewer");
                dir.mkdirs();
                v.put(MediaStore.Images.Media.DATA, new File(dir, name).getAbsolutePath());
            }
            Uri u = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (u == null) return null;
            try (java.io.OutputStream os = getContentResolver().openOutputStream(u)) { os.write(data); }
            if (Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues done = new android.content.ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(u, done, null, null);
            }
            return u;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean scanAllowed() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void walk(File dir, int depth, List<File> found, HashSet<String> seen, int[] count) {
        if (dir == null || depth > 8 || count[0] > 30000) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            count[0]++;
            String n = f.getName();
            if (f.isDirectory()) {
                if (n.startsWith(".") || (depth == 0 && n.equals("Android"))) continue;
                walk(f, depth + 1, found, seen, count);
            } else if (n.toLowerCase().endsWith(".skp") && seen.add(f.getAbsolutePath())) {
                found.add(f);
            }
        }
    }

    private WebResourceResponse localResponse(Uri u) {
        try {
            if (!scanAllowed()) throw new Exception("no permission");
            String p = u.getQueryParameter("path");
            if (p == null || !p.toLowerCase().endsWith(".skp")) throw new Exception("bad path");
            File f = new File(p);
            Map<String, String> h = new HashMap<>();
            h.put("Access-Control-Allow-Origin", "*");
            h.put("Cache-Control", "no-store");
            return new WebResourceResponse("application/octet-stream", null, 200, "OK", h, new FileInputStream(f));
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(), null);
        }
    }

    private WebResourceResponse incomingResponse() {
        try {
            if (incomingUri == null) throw new Exception("no file");
            InputStream in = getContentResolver().openInputStream(incomingUri);
            Map<String, String> h = new HashMap<>();
            h.put("Access-Control-Allow-Origin", "*");
            h.put("Cache-Control", "no-store");
            return new WebResourceResponse("application/octet-stream", null, 200, "OK", h, in);
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(), null);
        }
    }

    private static String mime(String p) {
        String l = p.toLowerCase();
        if (l.endsWith(".html")) return "text/html";
        if (l.endsWith(".js") || l.endsWith(".mjs")) return "text/javascript";
        if (l.endsWith(".css")) return "text/css";
        if (l.endsWith(".json")) return "application/json";
        if (l.endsWith(".woff2")) return "font/woff2";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }

    /** 카톡, 내 파일에서 넘어온 파일을 기억해 둡니다 */
    private boolean takeIntent(Intent it) {
        if (it == null) return false;
        Uri u = null;
        if (Intent.ACTION_VIEW.equals(it.getAction())) u = it.getData();
        else if (Intent.ACTION_SEND.equals(it.getAction())) {
            Parcelable p = it.getParcelableExtra(Intent.EXTRA_STREAM);
            if (p instanceof Uri) u = (Uri) p;
        }
        if (u == null) return false;
        String name = "model.skp";
        long size = 0;
        try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && c.getString(ni) != null) name = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
            }
        } catch (Exception ignored) {
            String last = u.getLastPathSegment();
            if (last != null) name = last;
        }
        incomingUri = u;
        incomingName = name;
        incomingSize = size;
        incomingPending = true;
        return true;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (takeIntent(intent) && web != null) {
            incomingPending = false;
            web.evaluateJavascript("window.onIncomingFile && window.onIncomingFile()", null);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK || pickCallback == null) return;
        Uri[] res = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getData() != null) res = new Uri[]{data.getData()};
            else if (data.getClipData() != null && data.getClipData().getItemCount() > 0)
                res = new Uri[]{data.getClipData().getItemAt(0).getUri()};
        }
        pickCallback.onReceiveValue(res);
        pickCallback = null;
    }

    @Override
    public void onBackPressed() {
        // 열려 있는 메뉴가 있으면 먼저 닫고, 두 번 누르면 종료
        if (web != null) {
            web.evaluateJavascript("(function(){var d=document.getElementById('drawer');if(d&&!d.hidden){var b=document.querySelector('#rail2 button[aria-pressed=\"true\"]');if(b){b.click();return 1;}}return 0;})()", v -> {
                if ("1".equals(v)) return;
                long now = System.currentTimeMillis();
                if (now - lastBack < 2000) finish();
                else {
                    lastBack = now;
                    Toast.makeText(this, "한 번 더 누르면 종료됩니다.", Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }
        super.onBackPressed();
    }
}
