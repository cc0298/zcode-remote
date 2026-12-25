package com.zcode.remote;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ZCode 手机版 —— 独立 App 外壳
 *
 * 把 ZCode 的手机远程控制网页装进一个独立 App。
 * 登录信息存在本 App 自己的私有目录，跟手机浏览器完全分开，清浏览器不会掉登录。
 *
 * 链接不是写死的：ZCode 的远程控制链接每次都会变（电脑上点"停止"就失效）。
 * 所以本 App 登记成"这类链接的打开方式"——你用手机相机扫电脑上的二维码，
 * 手机问"用哪个打开"时选 ZCode，链接就存进 App 了。以后失效了再扫一次即可，
 * 不需要重新配置。
 *
 * v1.2 起加了两样：
 *  1. 切后台保持连接。以前一切后台就把网页冻住，心跳断掉，回来要重新"连接 Win"；
 *     现在网页在后台照常跑，再用一个前台服务把进程留住。
 *  2. 插入相册图片。网页自带的入口很小、不好找，所以外壳在输入框下面那排工具按钮里
 *     紧挨着加了一个图片按钮：
 *     选图 → 缩小 → 交给网页的输入框。系统"分享到 ZCode"也走这条路。
 *
 * v1.3 起不再有任何开关和菜单：切后台保持连接、熄屏也保持连接（唤醒锁）都是永远开着的。
 * 这两样在荣耀上必须靠系统设置配合（应用启动管理里设成手动管理、允许后台活动），
 * 那是机主在手机设置里做的事，App 覆盖安装不会丢，卸载重装会丢。
 */
public class MainActivity extends Activity {

    private static final String PREF = "shell";
    private static final String KEY_LINK = "link";
    private static final String KEY_HINT = "fab_hint_shown";
    private static final String KEY_NOTIF = "notif_asked";
    private static final String ALERT_CHANNEL = "task_done";  // 任务完成提醒：响铃、震动
    private static final int ALERT_ID = 2001;

    private static final int REQ_FILE = 1001;   // 网页自己要文件
    private static final int REQ_PICK = 1002;   // 悬浮按钮选图
    private static final int REQ_NOTIF = 1003;

    /** 交给网页的图片最长边。原图动辄十几 MB，传不动，模型也用不到那么大 */
    private static final int MAX_SIDE = 2000;
    /** 截图保持 PNG（文字清晰）；超过这个大小才转 JPG */
    private static final int PNG_LIMIT = 1500000;

    private static MainActivity instance;   // 只给通知栏的"退出 ZCode"用，onDestroy 里清掉

    private WebView web;
    private ScrollView setupScroll;
    private LinearLayout setupBox;
    private TextView setupMsg;
    private EditText linkInput;
    private FrameLayout root;
    private SharedPreferences prefs;
    private ImageButton fab;
    private Runnable composerWatch;   // 每秒看一眼网页上有没有输入框，决定图片按钮显示不显示

    private static boolean foreground;        // 界面现在在前台

    private ValueCallback<Uri[]> filePathCallback;
    private boolean loadFailed;        // 这次加载是不是失败了（失败就别把设置页收起来）
    private boolean inSetup;           // 现在是不是停在设置页（迟到的网页回调不许把它收走）
    private boolean pageReady;         // 远程网页加载完了，可以往里送图片
    private Uri[] pendingImages;       // 网页还没好，先攒着的图片

    private String injectTemplate;     // res/raw/inject.js
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private int injectTries;


    /**
     * 让网页以为自己一直在前台的那个 WebView。
     * 系统觉得网页"看不见"时会限制它的定时器，网页跟电脑的心跳就发不出去，连接被判掉；
     * 所以窗口可见性一律报"看得见"。
     */
    private class LiveWebView extends WebView {
        LiveWebView(Context c) {
            super(c);
        }

        @Override
        public void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(VISIBLE);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;
        prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        try {
            injectTemplate = readRaw(R.raw.inject);
        } catch (Exception e) {
            injectTemplate = "";
        }

        // 调试版才开：连着 adb 能用 Chrome 的开发者工具看网页内部。正式版不开。
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#161616"));

        web = createWebView();
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        buildSetupBox();
        setupScroll.setVisibility(View.GONE);
        buildFab();

        setContentView(root);
        setupWeb(web);

        Uri[] shared = takeSharedImages(getIntent());
        String fromIntent = pickLink(getIntent());
        String link = fromIntent != null ? fromIntent : prefs.getString(KEY_LINK, null);
        if (fromIntent != null) saveLink(fromIntent);
        if (link != null) {
            loadLink(link);
        } else {
            showSetup(null);
            if (shared != null) toast("先扫码连上电脑，才能发送图片");
            shared = null;
        }
        pendingImages = shared;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        Uri[] shared = takeSharedImages(intent);
        String link = pickLink(intent);
        if (link != null) {
            saveLink(link);
            loadLink(link);
        }
        if (shared != null) {
            if (pageReady) injectImages(shared);
            else pendingImages = shared;
        }
    }

    /** 只认 ZCode 远程控制那类链接，别的链接不抢 */
    private String pickLink(Intent intent) {
        if (intent == null) return null;
        Uri u = intent.getData();
        if (u == null) return null;
        if (!"https".equalsIgnoreCase(u.getScheme())) return null;
        String host = u.getHost();
        String path = u.getPath();
        if (host == null || path == null) return null;
        String h = host.toLowerCase();
        boolean hostOk = h.equals("zcode.z.ai") || h.endsWith(".z.ai")
                || h.endsWith(".zhipuai.cn") || h.endsWith(".bigmodel.cn");
        if (!hostOk) return null;
        if (!path.startsWith("/remote")) return null;
        // 没带参数的裸入口打开只会报"连接已失效"，不拿它当链接
        if (TextUtils.isEmpty(u.getQuery())) return null;
        return u.toString();
    }

    /** "分享图片到 ZCode"：把图片从分享意图里取出来。取过就把动作抹掉，免得转屏时重复处理 */
    private Uri[] takeSharedImages(Intent intent) {
        if (intent == null) return null;
        String action = intent.getAction();
        boolean multi = Intent.ACTION_SEND_MULTIPLE.equals(action);
        if (!Intent.ACTION_SEND.equals(action) && !multi) return null;
        intent.setAction(null);

        ArrayList<Uri> out = new ArrayList<Uri>();
        if (intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                Uri u = intent.getClipData().getItemAt(i).getUri();
                if (u != null) out.add(u);
            }
        }
        if (multi) {
            ArrayList<Uri> list = getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM);
            if (list != null) out.addAll(list);
        } else {
            Uri one = getParcelableExtra(intent, Intent.EXTRA_STREAM);
            if (one != null) out.add(one);
        }
        return out.isEmpty() ? null : out.toArray(new Uri[0]);
    }

    @SuppressWarnings({"unchecked", "deprecation"})
    private static Uri getParcelableExtra(Intent i, String key) {
        if (Build.VERSION.SDK_INT >= 33) return i.getParcelableExtra(key, Uri.class);
        return i.getParcelableExtra(key);
    }

    @SuppressWarnings({"unchecked", "deprecation"})
    private static ArrayList<Uri> getParcelableArrayListExtra(Intent i, String key) {
        if (Build.VERSION.SDK_INT >= 33) return i.getParcelableArrayListExtra(key, Uri.class);
        return i.getParcelableArrayListExtra(key);
    }

    private void saveLink(String link) {
        prefs.edit().putString(KEY_LINK, link).apply();
    }

    private void loadLink(String link) {
        setupScroll.setVisibility(View.GONE);
        web.setVisibility(View.VISIBLE);
        inSetup = false;
        pageReady = false;
        fab.setVisibility(View.GONE);
        web.loadUrl(link);
    }

    private WebView createWebView() {
        WebView w = new LiveWebView(this);
        w.setBackgroundColor(Color.parseColor("#161616"));
        // 别让系统在网页看不见时降低渲染进程的优先级：一降就可能被回收，网页就白屏了
        if (Build.VERSION.SDK_INT >= 26) {
            w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        return w;
    }

    /** 渲染进程崩了/被回收之后，按官方要求：旧的必须销毁，重新建一个 */
    private void rebuildWebView() {
        root.removeView(web);
        web.destroy();
        web = createWebView();
        setupWeb(web);
        root.addView(web, 0, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        String link = prefs.getString(KEY_LINK, null);
        if (link != null) loadLink(link);
        else showSetup(null);
    }

    private void setupWeb(final WebView w) {
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // localStorage：登录状态存在这里
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        // 登录要走"在新标签页里授权"。这里不开多窗口，让新标签直接在本 App 里打开，
        // 这样授权完才能自动跳回来，不会被甩到系统浏览器里去。
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(true);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(w, true);

        w.setWebViewClient(new WebViewClient() {

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                String scheme = u.getScheme();
                // 网页链接一律留在 App 里（登录、授权都要在 App 内完成）；
                // 只有电话、邮件这类非网页链接才交给系统。
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    return false;
                }
                openOutside(u);
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                loadFailed = false;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (!request.isForMainFrame()) return;
                loadFailed = true;
                showSetup("网络不通，或者服务器没响应。");
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse resp) {
                if (!request.isForMainFrame()) return;
                if (resp.getStatusCode() >= 400) {
                    loadFailed = true;
                    showSetup("服务器返回错误 " + resp.getStatusCode() + "。");
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 加载失败、或者用户主动打开了设置页：系统这次迟到的回调不能把设置页收走
                if (loadFailed || inSetup) return;
                setupScroll.setVisibility(View.GONE);
                web.setVisibility(View.VISIBLE);
                afterPageReady();
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                rebuildWebView();
                return true;    // 自己处理了，不用让系统把整个 App 杀掉
            }
        });

        w.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view,
                                             ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent i = params.createIntent();     // 按网页要求的类型来选文件
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                        params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
                try {
                    startActivityForResult(Intent.createChooser(i, "选择文件"), REQ_FILE);
                } catch (Exception e) {
                    filePathCallback = null;
                    toast("打不开文件选择器");
                    return false;
                }
                return true;
            }
        });

        // 要下载东西（比如桌面包）时，交给系统浏览器去下
        w.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent,
                                        String contentDisposition, String mimetype, long contentLength) {
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    openOutside(Uri.parse(url));
                } else {
                    toast("这个下载链接打不开");
                }
            }
        });
    }

    /** 远程网页加载完：亮出图片按钮、把保活服务挂上、把攒着的图片送进去 */
    private void afterPageReady() {
        pageReady = true;
        watchComposer();
        KeepAliveService.start(this);
        startRunProbe();
        askNotificationOnce();
        if (pendingImages != null) {
            Uri[] list = pendingImages;
            pendingImages = null;
            injectImages(list);
        } else if (!prefs.getBoolean(KEY_HINT, false)) {
            prefs.edit().putBoolean(KEY_HINT, true).apply();
            toast("盾牌右边的图片按钮可以插入相册图片");
        }
    }

    private void askNotificationOnce() {
        if (Build.VERSION.SDK_INT < 33 || prefs.getBoolean(KEY_NOTIF, false)) return;
        prefs.edit().putBoolean(KEY_NOTIF, true).apply();
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIF);
        }
    }

    // ====================== 插入图片 ======================

    private void pickImages() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(Intent.createChooser(i, "选择图片"), REQ_PICK);
        } catch (Exception e) {
            toast("打不开相册");
        }
    }

    /** 在后台线程把图片读小、转成 base64，再回到主线程交给网页 */
    private void injectImages(final Uri[] uris) {
        if (uris == null || uris.length == 0) return;
        injectTries = 0;
        toast(uris.length > 1 ? "正在处理 " + uris.length + " 张图片…" : "正在处理图片…");
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    JSONArray arr = new JSONArray();
                    for (int i = 0; i < uris.length; i++) arr.put(loadImage(uris[i], i + 1));
                    final String script = buildScript("auto", arr);
                    runOnUiThread(new Runnable() {
                        @Override public void run() { deliver(script, uris.length); }
                    });
                } catch (final Exception e) {
                    final String why = String.valueOf(e.getMessage()).replaceAll("\\s+", " ");
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            toast("图片读不出来" + (why.length() > 60 ? "（" + why.substring(0, 60) + "…）"
                                    : (why.isEmpty() || "null".equals(why) ? "" : "（" + why + "）")));
                        }
                    });
                }
            }
        });
    }

    /** 网页可能还在"连接中"、输入框还没出来：先探一下，有地方接了再送 */
    private void deliver(final String script, final int count) {
        if (web == null || injectTemplate.length() == 0) return;
        web.evaluateJavascript(buildScript("probe", null), new ValueCallback<String>() {
            @Override public void onReceiveValue(String v) {
                if (text(v).equals("no")) {
                    if (injectTries++ < 30) {
                        web.postDelayed(new Runnable() {
                            @Override public void run() { deliver(script, count); }
                        }, 1000);
                    } else {
                        toast("网页里还没出现能接收图片的地方。等它连上电脑后，再点一次图片按钮");
                    }
                    return;
                }
                web.evaluateJavascript(script, new ValueCallback<String>() {
                    @Override public void onReceiveValue(String v2) { onInjected(text(v2), count); }
                });
            }
        });
    }

    private String buildScript(String mode, JSONArray files) {
        JSONObject p = new JSONObject();
        try {
            p.put("mode", mode);
            p.put("files", files != null ? files : new JSONArray());
        } catch (JSONException e) {
            // 不会发生
        }
        return injectTemplate.replace("__PAYLOAD__", p.toString());
    }

    private void onInjected(String r, int count) {
        String n = count > 1 ? count + " 张图片" : "图片";
        if (r.startsWith("ok:input")) {
            toast("已把" + n + "交给网页");
        } else if (r.startsWith("ok:")) {
            toast("已插入" + n + "，在输入框里确认后发送");
        } else if (r.startsWith("weak:")) {
            toast("已把" + n + "交给网页");
        } else if (r.startsWith("fail:no-input")) {
            toast("网页没接住图片，等它连上电脑后再点一次");
        } else if (r.startsWith("fail:no-target")) {
            toast("网页里没找到输入框。等它连上电脑后再点一次图片按钮");
        } else {
            toast("网页没接住图片，等它连上电脑后再点一次");
        }
    }

    /** 评价脚本返回的是 JSON 编码过的字符串：把两头引号去掉，null 当空 */
    private static String text(String v) {
        if (v == null || v.equals("null")) return "";
        return v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")
                ? v.substring(1, v.length() - 1) : v;
    }

    private JSONObject loadImage(Uri uri, int index) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        InputStream in = getContentResolver().openInputStream(uri);
        try {
            BitmapFactory.decodeStream(in, null, o);
        } finally {
            closeQuietly(in);
        }
        if (o.outWidth <= 0 || o.outHeight <= 0) throw new Exception("不是能识别的图片");

        // 先按 2 的倍数粗略缩小（省内存），再精确缩到最长边不超过 MAX_SIDE
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        in = getContentResolver().openInputStream(uri);
        Bitmap bmp;
        try {
            bmp = BitmapFactory.decodeStream(in, null, o2);
        } finally {
            closeQuietly(in);
        }
        if (bmp == null) throw new Exception("解码失败");
        bmp = upright(uri, bmp);

        int side = Math.max(bmp.getWidth(), bmp.getHeight());
        if (side > MAX_SIDE) {
            float sc = MAX_SIDE / (float) side;
            bmp = Bitmap.createScaledBitmap(bmp,
                    Math.max(1, Math.round(bmp.getWidth() * sc)),
                    Math.max(1, Math.round(bmp.getHeight() * sc)), true);
        }

        boolean png = "image/png".equalsIgnoreCase(o.outMimeType);
        byte[] data = null;
        if (png) {
            data = encode(bmp, Bitmap.CompressFormat.PNG, 100);
            if (data.length > PNG_LIMIT) png = false;
        }
        if (!png) data = encode(bmp, Bitmap.CompressFormat.JPEG, 88);
        bmp.recycle();

        String stamp = new SimpleDateFormat("MMdd_HHmmss", Locale.US).format(new Date());
        JSONObject f = new JSONObject();
        f.put("name", "zcode_" + stamp + "_" + index + (png ? ".png" : ".jpg"));
        f.put("type", png ? "image/png" : "image/jpeg");
        f.put("b64", Base64.encodeToString(data, Base64.NO_WRAP));
        return f;
    }

    private static byte[] encode(Bitmap bmp, Bitmap.CompressFormat fmt, int quality) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(fmt, quality, bos);
        return bos.toByteArray();
    }

    /** 手机拍的照片方向记在 EXIF 里，按它把图摆正 */
    private Bitmap upright(Uri uri, Bitmap bmp) {
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        InputStream in = null;
        try {
            in = getContentResolver().openInputStream(uri);
            if (in != null) {
                orientation = new ExifInterface(in).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            }
        } catch (Exception ignore) {
            // 读不到方向就当是正的
        } finally {
            closeQuietly(in);
        }
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90: m.postRotate(90); break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.postRotate(180); break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.postRotate(270); break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.preScale(-1, 1); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.preScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: m.postRotate(90); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: m.postRotate(-90); m.postScale(-1, 1); break;
            default: return bmp;
        }
        Bitmap out = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        if (out != bmp) bmp.recycle();
        return out;
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try { in.close(); } catch (Exception ignore) { }
        }
    }

    private String readRaw(int id) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        InputStream in = getResources().openRawResource(id);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    // ====================== 图片按钮 ======================

    /**
     * "插入图片"按钮：嵌在官方网页输入框下面那排工具按钮里，紧跟在「+」（添加上下文）和
     * 盾牌（切换模式）右边。样式照它们来：同一种线条图标、同样大小、没有底色和圆圈。
     *
     * 位置是照网页实测的尺寸写死的（那一排：贴底 28，三个按钮依次在 20、52、84，每个 28、间隔 4），
     * 不响应拖动。用"贴底"定位：键盘弹出、输入框变高时，它跟着那一排一起走。
     */
    private void buildFab() {
        fab = new ImageButton(this);
        fab.setImageResource(R.drawable.ic_add_photo);
        fab.setScaleType(ImageView.ScaleType.FIT_CENTER);
        // 图标画 16dp（和旁边按钮里的图标一样大）；外面多留的空白只算点击范围、不画东西
        int pad = dp(10);
        fab.setPadding(pad, pad, pad, pad);
        // 按下去有一个淡淡的圆晕，和网页按钮的手感一致
        TypedValue ripple = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)) {
            fab.setBackgroundResource(ripple.resourceId);
        }
        fab.setContentDescription("插入相册图片");
        fab.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickImages(); }
        });
        // 按钮整体 36dp，图标居中后正好落在网页第三个按钮的位置（84~112）和高度上（贴底 28）
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM | Gravity.START);
        lp.leftMargin = dp(80);
        lp.bottomMargin = dp(24);
        root.addView(fab, lp);
        fab.setVisibility(View.GONE);

        // 更早的版本允许拖动，位置存在这两个键里；现在位置写死，把它们清掉
        prefs.edit().remove("fab_x").remove("fab_y").apply();
    }

    /**
     * 每秒看一眼网页上有没有输入框：有才显示按钮。不在聊天页（比如任务列表）时那一排不存在，
     * 按钮孤零零地贴在左下角很怪，也容易被误点。
     */
    private void watchComposer() {
        web.removeCallbacks(composerWatch);
        composerWatch = new Runnable() {
            @Override public void run() {
                if (web == null || !pageReady) return;
                // 认输入框：官方网页用的是"可编辑区域"，这里把几种常见写法都算上，网页改版也不容易认不出
                web.evaluateJavascript(
                        "(function(){var e=document.querySelector('[contenteditable=\"true\"],[contenteditable=\"\"],[role=\"textbox\"],textarea');"
                        + "if(!e)return false;var r=e.getBoundingClientRect();"
                        + "return r.width>0&&r.height>0&&r.top>=0&&r.bottom<=innerHeight+1;})()",
                        new ValueCallback<String>() {
                            @Override public void onReceiveValue(String v) {
                                boolean show = pageReady && "true".equals(v);
                                if (fab != null && fab.isShown() != show) {
                                    fab.setVisibility(show ? View.VISIBLE : View.GONE);
                                }
                            }
                        });
                web.postDelayed(composerWatch, 1000);
            }
        };
        web.postDelayed(composerWatch, 0);
    }

    // ====================== 原有部分 ======================

    /** 还没连上 / 连不上时显示的页面：教怎么扫码，另外留一个粘贴框兜底 */
    private void buildSetupBox() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#161616"));
        setupScroll = scroll;

        setupBox = new LinearLayout(this);
        setupBox.setOrientation(LinearLayout.VERTICAL);
        setupBox.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(24);
        setupBox.setPadding(pad, dp(40), pad, dp(40));
        scroll.addView(setupBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("连上你的电脑");
        title.setTextSize(22);
        title.setTextColor(Color.parseColor("#EDEDED"));
        setupBox.addView(title);

        setupMsg = new TextView(this);
        setupMsg.setTextSize(14);
        setupMsg.setTextColor(Color.parseColor("#FFB454"));
        setupMsg.setPadding(0, dp(10), 0, 0);
        setupMsg.setVisibility(View.GONE);
        setupBox.addView(setupMsg);

        String[] steps = {
            "1  电脑上打开 ZCode，点左下角的手机图标",
            "2  用手机相机扫屏幕上的二维码",
            "3  手机问「用哪个打开」时，选 ZCode"
        };
        for (String st : steps) {
            TextView t = new TextView(this);
            t.setText(st);
            t.setTextSize(15);
            t.setTextColor(Color.parseColor("#C8C8C8"));
            t.setPadding(0, dp(18), 0, 0);
            setupBox.addView(t);
        }

        TextView note = new TextView(this);
        note.setText("链接每次都会变，失效了再扫一次就行，不用重新设置。");
        note.setTextSize(13);
        note.setTextColor(Color.parseColor("#8A8A8A"));
        note.setPadding(0, dp(20), 0, 0);
        setupBox.addView(note);

        View divider = new View(this);
        divider.setBackgroundColor(Color.parseColor("#2C2C2C"));
        LinearLayout.LayoutParams dpv = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        dpv.topMargin = dp(28);
        divider.setLayoutParams(dpv);
        setupBox.addView(divider);

        TextView pasteTitle = new TextView(this);
        pasteTitle.setText("扫不了？把链接粘在下面");
        pasteTitle.setTextSize(14);
        pasteTitle.setTextColor(Color.parseColor("#C8C8C8"));
        pasteTitle.setPadding(0, dp(24), 0, dp(10));
        setupBox.addView(pasteTitle);

        linkInput = new EditText(this);
        linkInput.setHint("https://zcode.z.ai/remote/...");
        linkInput.setTextSize(13);
        linkInput.setTextColor(Color.parseColor("#EDEDED"));
        linkInput.setHintTextColor(Color.parseColor("#666666"));
        linkInput.setBackgroundColor(Color.parseColor("#222222"));
        linkInput.setPadding(dp(12), dp(12), dp(12), dp(12));
        linkInput.setSingleLine(false);
        linkInput.setMaxLines(4);
        setupBox.addView(linkInput);

        Button go = new Button(this);
        go.setText("用这个链接连接");
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        gl.topMargin = dp(14);
        go.setLayoutParams(gl);
        go.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String typed = linkInput.getText().toString().trim();
                if (typed.isEmpty()) {
                    toast("先把链接粘进来");
                    return;
                }
                Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse(typed));
                String ok = pickLink(probe);
                if (ok == null) {
                    toast("这个链接不是 ZCode 远程控制的链接");
                    return;
                }
                saveLink(ok);
                loadLink(ok);
            }
        });
        setupBox.addView(go);

        root.addView(scroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void showSetup(String why) {
        if (why == null) {
            setupMsg.setVisibility(View.GONE);
        } else {
            setupMsg.setText(why);
            setupMsg.setVisibility(View.VISIBLE);
        }
        inSetup = true;
        pageReady = false;
        fab.setVisibility(View.GONE);
        web.setVisibility(View.GONE);
        setupScroll.setVisibility(View.VISIBLE);
        KeepAliveService.stop(this);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void openOutside(Uri u) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, u);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("这个链接打不开");
        }
    }

    // ====================== 任务完成提醒 ======================

    private boolean wasRunning;      // 上一次看的时候，网页上 GLM 还在干活
    private int idleCount;           // 连着几次看到「发送」了（要连着三次才算真做完）
    private final Runnable runProbe = new Runnable() {
        @Override public void run() {
            if (web == null || !pageReady) return;
            // 网页上：GLM 在干活时输入框里那一排有「停止…」按钮，干完了变回「发送」。
            // 先看"显示着的"按钮；一个都没显示时（干活中途网页会把按钮藏一下）再退一步看"存不存在"的
            // 「停止…」，这样按钮闪一下不会被当成"做完了"。
            web.evaluateJavascript("(function(){var bs=document.querySelectorAll('form button, [class*=composer] button');"
                            + "var last='',stop='',send='';"
                            + "for(var i=0;i<bs.length;i++){var a=bs[i].getAttribute('aria-label')||bs[i].title||'';"
                            + "if(!a)continue;var r=bs[i].getBoundingClientRect();"
                            + "if(r.width<=0||r.height<=0)continue;last=a;"
                            + "if(a==='发送')send=a;else if(a.indexOf('停止')===0)stop=a;}"
                            + "if(stop)return stop;if(send)return send;"
                            + "for(var j=0;j<bs.length;j++){var b=bs[j].getAttribute('aria-label')||'';"
                            + "if(b.indexOf('停止')===0)return b;}"
                            + "return last?('other:'+last):'';})()",
                    new ValueCallback<String>() {
                        @Override public void onReceiveValue(String v) { onRunState(text(v)); }
                    });
            web.postDelayed(runProbe, 2000);
        }
    };

    private void startRunProbe() {
        wasRunning = false;
        idleCount = 0;
        web.removeCallbacks(runProbe);
        web.postDelayed(runProbe, 2000);
    }

    private void onRunState(String state) {
        if (state.startsWith("停止")) {
            if (!wasRunning) Log.i("ZCodeRun", "GLM is working");
            wasRunning = true;
            idleCount = 0;
            KeepAliveService.setBusy(this, true);
            return;
        }
        if (!wasRunning) return;
        // 连着三次（约 6 秒）都看到「发送」才算做完：中途按钮会闪一下，只看一次会误判
        if (state.equals("发送") && ++idleCount < 3) return;
        if (state.equals("发送") || state.startsWith("other:") || state.isEmpty()) {
            if (!state.equals("发送")) Log.i("ZCodeRun", "no stop button seen; last button label: " + state);
            wasRunning = false;
            idleCount = 0;
            KeepAliveService.setBusy(this, false);
            boolean bg = !foreground;
            Log.i("ZCodeRun", "GLM finished; app in background=" + bg + (bg ? " -> notifying" : ""));
            if (bg) notifyDone();
        }
    }

    /** GLM 干完了而用户在别的 App 里：响一声、震一下，通知栏挂一条，点一下就回到 ZCode */
    private void notifyDone() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    ALERT_CHANNEL, "任务完成提醒", NotificationManager.IMPORTANCE_HIGH);
            ch.enableVibration(true);
            ch.setVibrationPattern(new long[] { 0, 300, 200, 300 });
            ch.setDescription("GLM 做完任务时响铃、震动提醒");
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, ALERT_CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("ZCode：任务完成了")
                .setContentText("GLM 已经做完，点这里回去看结果")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setDefaults(Build.VERSION.SDK_INT < 26 ? Notification.DEFAULT_ALL : 0);
        try {
            nm.notify(ALERT_ID, b.build());
        } catch (Exception ignore) {
            // 系统不让发就算了（比如通知权限被关了）
        }
    }

    private void toast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK) {
            ArrayList<Uri> list = pickedUris(resultCode, data);
            if (!list.isEmpty()) injectImages(list.toArray(new Uri[0]));
            return;
        }
        if (requestCode == REQ_FILE) {
            if (filePathCallback == null) return;
            ArrayList<Uri> list = pickedUris(resultCode, data);
            // 取消选择时必须回一个 null，不然网页那边的文件框会一直等着
            filePathCallback.onReceiveValue(list.isEmpty() ? null : list.toArray(new Uri[0]));
            filePathCallback = null;
        }
    }

    /** 把选择器的返回结果统一成一组 Uri（多选在 ClipData 里，单选在 data 里）；用户取消就是空的 */
    private ArrayList<Uri> pickedUris(int resultCode, Intent data) {
        ArrayList<Uri> out = new ArrayList<Uri>();
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    Uri u = data.getClipData().getItemAt(i).getUri();
                    if (u != null) out.add(u);
                }
            }
            if (out.isEmpty() && data.getData() != null) out.add(data.getData());
        }
        return out;
    }

    @Override
    public void onBackPressed() {
        if (setupScroll.getVisibility() == View.VISIBLE) {
            // 在设置页按返回：退到后台
            moveTaskToBack(true);
            return;
        }
        if (web.canGoBack()) {
            web.goBack();
        } else {
            // 不退出，只退到后台，回来还是原样
            moveTaskToBack(true);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        if (pageReady) watchComposer();     // 回到前台，继续盯着有没有输入框
    }

    @Override
    protected void onStop() {
        // 在后台时不用每秒去问网页，省点电
        if (web != null && composerWatch != null) web.removeCallbacks(composerWatch);
        foreground = false;
        super.onStop();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 注意：这里故意不再调 web.onPause() / web.pauseTimers()。
        // 一冻结，网页跟电脑的心跳就发不出去，连接会被判掉，回来就得重新"连接 Win"等好几秒。
        CookieManager.getInstance().flush();   // 立刻把登录写进磁盘
    }

    @Override
    protected void onResume() {
        super.onResume();
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(ALERT_ID);
        // 网页被骗成"一直可见"，于是回到前台时它收不到系统的 visibilitychange。
        // 网页常靠这个信号做"回前台就检查一次连接"，所以这里补发一个（外加 focus）。
        if (pageReady) {
            web.evaluateJavascript("(function(){document.dispatchEvent(new Event('visibilitychange'));"
                    + "window.dispatchEvent(new Event('focus'));})()", null);
        }
    }

    /** 通知栏的"退出 ZCode"会调这里 */
    static void exitApp() {
        if (instance != null) instance.finishAndRemoveTask();
    }

    @Override
    protected void onDestroy() {
        if (instance == this) instance = null;
        io.shutdown();
        if (web != null) {
            web.destroy();
        }
        super.onDestroy();
    }
}
