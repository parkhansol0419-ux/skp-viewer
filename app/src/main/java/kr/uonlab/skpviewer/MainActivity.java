package kr.uonlab.skpviewer;

import android.app.Activity;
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
import java.util.HashMap;
import java.util.Map;

/**
 * SKP Viewer: 뷰어 화면(HTML)을 앱 안에 넣어 두고 인터넷 없이 보여줘요.
 * 앱 안의 파일은 https://appassets.androidplatform.net/ 주소로 내보내서
 * 브라우저와 똑같이 저장(최근 파일, 장면 메모)과 변환이 돌아가게 해요.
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
        takeIntent(getIntent());
        makeWebView();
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
                // 큰 도면에서 메모리가 모자라 화면이 꺼지면 앱은 살려 두고 화면만 다시 띄워요
                root.removeView(web);
                web.destroy();
                web = null;
                Toast.makeText(MainActivity.this, "메모리가 모자라 화면을 다시 열었어요", Toast.LENGTH_LONG).show();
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
                    startActivityForResult(Intent.createChooser(i, "도면 파일 고르기"), PICK);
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

    /** 카톡, 내 파일에서 넘어온 파일을 기억해 둬요 */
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
                    Toast.makeText(this, "한 번 더 누르면 종료돼요", Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }
        super.onBackPressed();
    }
}
