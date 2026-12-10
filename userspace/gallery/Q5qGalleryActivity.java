package org.q5q.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.util.LruCache;
import android.util.Size;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Fold5 (q5q_gallery, 30/10): la nostra Galleria. Si apre dal tasto anteprima della fotocamera (al posto di
 * Google Foto), dall'icona "Galleria" e da qualsiasi app che apre una foto o un video.
 * Griglia per album, visore con zoom e scorrimento, video, e gli strumenti IA della ROM sulla NPU:
 * Upscaling (super-risoluzione x2 / x4, anche solo della zona ingrandita), Migliora (nitidezza IA + look
 * "profondita' e colore"), Nitidezza IA, Gomma magica. I risultati si salvano come copia in Immagini/Q5Q:
 * l'originale non viene mai toccato.
 */
public class Q5qGalleryActivity extends Activity {
    private static final String TAG = "Q5qGallery";
    private static final int REQ_PERM = 41, REQ_DELETE = 42;
    /** limite dell'immagine elaborata e del risultato dell'upscaling (memoria) */
    private static final long MAX_IN_PX = 24_000_000L, MAX_OUT_PX = 32_000_000L;

    static final class Item {
        long id; Uri uri; boolean video; String name, bucket, path; long date, size, modified; int w, h;
        String searchName = "", searchBucket = "", year = "", month = ""; long dur;
        String mime, data;                              // M499: tipo e percorso del file (lettura diretta, piu' veloce)
        boolean raw;                                    // file RAW (DNG)
        long rawTwin = -1;                              // JPEG con il suo DNG gemello (stesso scatto Pro)
        boolean hiddenTwin;                             // DNG che ha gia' il JPEG gemello: mostrato nel filtro RAW
    }

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private static final int PANEL = 0xff18131f, MUTED = 0xffbab1c6, TEXT = 0xfff8f3ff;
    private static final int VIOLET = 0xff552783, ACCENT = 0xffddc0ff;
    private final ThreadPoolExecutor mThumbs = new ThreadPoolExecutor(3, 3, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(60), new ThreadPoolExecutor.DiscardOldestPolicy());
    private final ExecutorService mLibraryLoad = Executors.newSingleThreadExecutor();
    private final ExecutorService mViewerLoad = Executors.newSingleThreadExecutor();
    private final ExecutorService mScanLoad = Executors.newSingleThreadExecutor();
    private Future<?> mScanRequest;
    private Future<?> mPendingPreview;
    private int mViewerGeneration;
    private int mThumbEdge;
    private final ExecutorService mWork = Executors.newSingleThreadExecutor();
    private LruCache<String, Bitmap> mCache;
    private final List<Item> mAll = new ArrayList<>();
    private final List<Item> mShown = new ArrayList<>();
    private final List<String> mAlbums = new ArrayList<>();
    private String mAlbum = null;                       // null = tutte
    private Uri mExternalUri;                           // foto aperta da un'altra app (fuori dalla libreria)

    // viste (M499: griglia su GPU con vetro dal vivo, visore a tasselli)
    private FrameLayout mRoot;
    private FrameLayout mGridPage;
    private Q5qGrid mGridView;
    private LinearLayout mHeader;
    private TextView mHeaderTitle;
    private Button mAlbumButton;
    private final List<String> mAlbumLabels = new ArrayList<>();
    private final TextView[] mMediaTabs = new TextView[5];
    private int mMediaFilter;                           // 0 tutti, 1 foto, 2 video, 3 preferiti, 4 RAW
    private TextView mCollectionCount;
    private TextView mEmpty;
    private FrameLayout mViewer;
    private View mViewerBg;
    private Q5qPhotoView mPhoto;
    private VideoView mVideo;
    private LinearLayout mTopBar, mTools, mResultBar, mBottomBar;
    private HorizontalScrollView mToolScroll;
    private TextView mTitle, mSubTitle, mBusyText, mFavButton;
    private LinearLayout mBusy;
    private LinearLayout mAdjustPanel, mInfoPanel;
    private int mPos = -1;
    private Bitmap mShownBmp;                           // anteprima della foto corrente
    private Bitmap mResult, mBefore;                    // risultato in attesa di salvataggio
    private String mResultTag;
    private boolean mBarsHidden;
    private volatile boolean mDestroyed;
    private boolean mSelMode;
    private final java.util.HashSet<Long> mSel = new java.util.HashSet<>();
    private LinearLayout mSelBar;
    private TextView mSelCount;
    private List<Uri> mPendingDelete;
    private boolean mFromCamera;                        // aperta dal tasto anteprima della fotocamera
    private String mExternalPath;                       // file da mostrare subito (fotocamera)
    private final java.util.Set<Long> mFav = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private int mInsetTop, mInsetBottom, mInsetLeft, mInsetRight;

    private int dp(float v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    // ============================================================================================ avvio

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        android.view.Window win = getWindow();
        win.setDecorFitsSystemWindows(false);
        win.setStatusBarColor(Color.TRANSPARENT);
        win.setNavigationBarColor(Color.TRANSPARENT);
        win.setNavigationBarContrastEnforced(false);
        win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.BLACK));
        int mem = (int) Math.min(Runtime.getRuntime().maxMemory() / 6, 160L << 20);
        mCache = new LruCache<String, Bitmap>(mem) {
            @Override protected int sizeOf(String k, Bitmap v) { return v.getAllocationByteCount(); }
        };
        loadFav();
        buildUi();
        startThumbWorkers();
        if (getOnBackInvokedDispatcher() != null) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, mBack);
        }
        handleIntent(getIntent(), true);
    }

    @Override
    protected void onNewIntent(Intent in) {
        super.onNewIntent(in);
        setIntent(in);
        handleIntent(in, false);
    }

    /** foto da aprire subito: l'ultima scattata (tasto della fotocamera) o quella aperta da un'altra app */
    private void handleIntent(Intent in, boolean first) {
        mExternalUri = null; mExternalPath = null;
        mFromCamera = in != null && in.getBooleanExtra("from-Camera", false);
        String fp = in != null ? in.getStringExtra("filepath") : null;
        Uri d = in != null ? in.getData() : null;
        if (d != null && !"secmedia".equals(d.getAuthority())) mExternalUri = d;
        RectF from = null;
        try {
            android.graphics.Rect vr = in != null ? in.getParcelableExtra("view-rect-animating-from", android.graphics.Rect.class) : null;
            if (vr != null && !vr.isEmpty()) from = new RectF(vr);
        } catch (Throwable ignored) { }
        if (fp != null && hasPerm() && new File(fp).canRead()) {
            mExternalPath = fp;
            openFast(fp, from);                                 // subito, senza aspettare la libreria
            reload(false);
            return;
        }
        if (hasPerm()) reload(mExternalUri != null);
        else {
            requestPermissions(new String[]{"android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO"}, REQ_PERM);
            if (mExternalUri != null) openExternalOnly();
        }
    }

    /** apertura istantanea dal file appena scattato: la libreria si carica dopo e la foto resta dov'e' */
    private void openFast(String fp, RectF from) {
        File f = new File(fp);
        Item it = new Item();
        it.id = -1; it.uri = Uri.fromFile(f); it.data = fp; it.name = f.getName();
        it.date = f.lastModified(); it.size = f.length(); it.modified = f.lastModified() / 1000;
        String low = fp.toLowerCase(Locale.ROOT);
        it.video = low.endsWith(".mp4") || low.endsWith(".mov") || low.endsWith(".3gp") || low.endsWith(".mkv");
        it.raw = low.endsWith(".dng");
        mShown.clear(); mShown.add(it);
        mGridView.dataChanged();
        openViewer(0, from);
    }

    private final OnBackInvokedCallback mBack = () -> {
        if (this.mVideoEdit != null) { this.mRoot.removeView(this.mVideoEdit); this.mVideoEdit = null; return; }
        if (mAdjustPanel != null && mAdjustPanel.getVisibility() == View.VISIBLE) { closeAdjust(false); return; }
        if (mInfoPanel != null && mInfoPanel.getVisibility() == View.VISIBLE) { mInfoPanel.setVisibility(View.GONE); return; }
        if (mSelMode) { exitSel(); return; }
        if (mViewer.getVisibility() == View.VISIBLE) {
            if (mResult != null) { discardResult(); return; }
            if (mFromCamera || (mExternalUri != null && mAll.isEmpty()) || (mExternalUri != null && getIntent() != null
                    && Intent.ACTION_VIEW.equals(getIntent().getAction()))) {
                finish(); overridePendingTransition(0, android.R.anim.fade_out);
                return;
            }
            closeViewer();
        } else if (this.mQuery.length() > 0) { this.mSearch.setText(""); }
        else finish();
    };

    private boolean hasPerm() {
        return checkSelfPermission("android.permission.READ_MEDIA_IMAGES") == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        super.onRequestPermissionsResult(req, p, r);
        if (req != REQ_PERM) return;
        if (hasPerm()) {
            Intent in = getIntent();
            String fp = in != null ? in.getStringExtra("filepath") : null;
            if (fp != null && new File(fp).canRead() && mViewer.getVisibility() != View.VISIBLE) { handleIntent(in, false); return; }
            reload(mExternalUri != null && mViewer.getVisibility() != View.VISIBLE);
        } else {
            mEmpty.setText("Per mostrare foto e video la Galleria ha bisogno del permesso.\nTocca qui per concederlo.");
            mEmpty.setVisibility(View.VISIBLE);
            mEmpty.setOnClickListener(v -> requestPermissions(
                    new String[]{"android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO"}, REQ_PERM));
        }
    }

    private boolean mFirstResume = true;

    @Override
    protected void onResume() {
        super.onResume();
        if (mFirstResume) { mFirstResume = false; return; }
        if (hasPerm() && mResult == null) reload(false);    // es. dopo la Gomma: compare la copia nuova
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_BACKGROUND) mCache.evictAll();
        else if (level >= TRIM_MEMORY_UI_HIDDEN || level == TRIM_MEMORY_RUNNING_LOW) mCache.trimToSize(mCache.maxSize() / 3);
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        synchronized (mQLock) { mQLock.notifyAll(); }
        mThumbs.shutdownNow();
        mWork.shutdownNow();
        mLibraryLoad.shutdownNow();
        mViewerLoad.shutdownNow();
        mScanLoad.shutdownNow();
        mMain.removeCallbacksAndMessages(null);
        mClipExec.shutdownNow();
        if (mPhoto != null) mPhoto.shutdown();
        super.onDestroy();
    }

    // ============================================================================================ preferiti

    private File favFile() { return new File(getFilesDir(), "q5q_preferiti.txt"); }

    private void loadFav() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(favFile()))) {
            String l;
            while ((l = r.readLine()) != null) try { mFav.add(Long.parseLong(l.trim())); } catch (NumberFormatException ignored) { }
        } catch (Throwable ignored) { }
    }

    private void saveFav() {
        final List<Long> copy = new ArrayList<>(mFav);
        mWork.execute(() -> {
            try (java.io.FileWriter fw = new java.io.FileWriter(favFile(), false)) { for (Long id : copy) fw.write(id + "\n"); }
            catch (Throwable ignored) { }
        });
    }

    private void toggleFav(Item it) {
        if (it == null || it.id < 0) return;
        if (!mFav.remove(it.id)) mFav.add(it.id);
        saveFav();
        updateFavButton();
        mGridView.invalidate();
    }

    // ============================================================================================ interfaccia (M499: vetro)

    private static final int GLASS = 0x5c14111c, GLASS_STRONG = 0x9e100d17, GLASS_LINE = 0x2effffff;
    private static final int CHIP_ON = 0xffe9e1ff, CHIP_ON_TEXT = 0xff17121f;

    private AlertDialog.Builder dlg() { return new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert); }

    private GradientDrawable surface(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    /** vetro: velo scuro traslucido con un filo di luce sul bordo (la sfocatura vera la disegna la vista sotto) */
    private GradientDrawable glass(int color, int radius) {
        GradientDrawable g = surface(color, radius);
        g.setStroke(Math.max(1, dp(0.8f)), GLASS_LINE);
        return g;
    }

    private RippleDrawable actionBackground(int color) {
        return new RippleDrawable(ColorStateList.valueOf(0x33ffffff), glass(color, 18), surface(Color.WHITE, 18));
    }

    private Button toolButton(String text, View.OnClickListener action) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(TEXT);
        button.setTextSize(14);
        button.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        button.setBackground(actionBackground(GLASS));
        button.setStateListAnimator(null);
        button.setPadding(dp(15), dp(5), dp(15), dp(5));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(44));
        button.setMinimumHeight(dp(44));
        button.setOnClickListener(action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.setMargins(dp(3), 0, dp(3), 0);
        button.setLayoutParams(params);
        return button;
    }

    private TextView chip(String text, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14);
        t.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(16), 0, dp(16), 0);
        t.setMinHeight(dp(36));
        t.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(36));
        lp.setMargins(dp(3), 0, dp(3), 0);
        t.setLayoutParams(lp);
        return t;
    }

    /** tasto del visore: simbolo sopra, etichetta sotto */
    private LinearLayout iconButton(String glyph, String label, View.OnClickListener l) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(4), dp(6), dp(4), dp(6));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, surface(Color.WHITE, 16)));
        TextView g = new TextView(this);
        g.setText(glyph); g.setTextColor(Color.WHITE); g.setTextSize(21); g.setGravity(Gravity.CENTER);
        TextView t = new TextView(this);
        t.setText(label); t.setTextColor(0xffd9d2e6); t.setTextSize(11.5f); t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        b.addView(g); b.addView(t);
        b.setOnClickListener(l);
        b.setContentDescription(label);
        return b;
    }

    private void updateMediaTabs() {
        for (int i = 0; i < mMediaTabs.length; i++) {
            TextView tab = mMediaTabs[i];
            if (tab == null) continue;
            boolean selected = i == mMediaFilter;
            tab.setBackground(selected ? surface(CHIP_ON, 18) : glass(GLASS, 18));
            tab.setTextColor(selected ? CHIP_ON_TEXT : TEXT);
        }
    }

    private void pickAlbum() {
        if (mAlbumLabels.isEmpty()) return;
        CharSequence[] options = mAlbumLabels.toArray(new CharSequence[0]);
        int checked = Math.max(0, mAlbums.indexOf(mAlbum));
        dlg().setTitle("Album")
                .setSingleChoiceItems(options, checked, (dialog, which) -> {
                    if (which >= mAlbums.size()) return;
                    mAlbum = mAlbums.get(which);
                    mAlbumButton.setText(albumName());
                    exitSel();
                    filter();
                    mGridView.scrollToTop();
                    dialog.dismiss();
                }).setNegativeButton("Chiudi", null).show();
    }

    private String albumName() {
        if (mAlbum == null) return "Album ▾";
        if (mAlbum.startsWith("#cat:")) return CATS[Integer.parseInt(mAlbum.substring(5))] + " ▾";
        return ("Camera".equals(mAlbum) ? "Fotocamera" : mAlbum) + " ▾";
    }

    private int columns() {
        int saved = getSharedPreferences("q5q_gal", 0).getInt("cols_" + (getResources().getConfiguration().screenWidthDp >= 540 ? "w" : "n"), 0);
        if (saved > 0) return saved;
        int width = getResources().getConfiguration().screenWidthDp;
        return width >= 540 ? Math.min(8, Math.max(5, width / 130)) : 4;
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (mGridView != null) { mGridView.setColumns(columns()); mMain.post(this::updateGridInsets); }
        mPhoto.post(() -> mPhoto.setMaxPreview(Math.max(2048, Math.round(Math.max(mRoot.getWidth(), mRoot.getHeight()) * 1.25f))));
    }

    private void buildUi() {
        mRoot = new FrameLayout(this);
        mRoot.setBackgroundColor(Color.BLACK);

        // --- pagina griglia: la griglia occupa tutto lo schermo, testata e barre ci galleggiano sopra in vetro
        mGridPage = new FrameLayout(this);
        mGridView = new Q5qGrid(this, mGridHost);
        mGridView.setColumns(columns());
        mGridPage.addView(mGridView, new FrameLayout.LayoutParams(-1, -1));

        mHeader = new LinearLayout(this);
        mHeader.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable hbg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0x8c0c0a12, 0x5c0c0a12});
        mHeader.setBackground(hbg);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(8), dp(12), dp(4));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        mHeaderTitle = new TextView(this);
        mHeaderTitle.setText("Galleria");
        mHeaderTitle.setTextColor(TEXT); mHeaderTitle.setTextSize(30);
        mHeaderTitle.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        mHeaderTitle.setOnClickListener(v -> mGridView.smoothToTop());
        titles.addView(mHeaderTitle);
        mCollectionCount = new TextView(this);
        mCollectionCount.setTextColor(MUTED);
        mCollectionCount.setTextSize(13);
        titles.addView(mCollectionCount);
        row.addView(titles, new LinearLayout.LayoutParams(0, -2, 1));
        Button selectBtn = toolButton("Seleziona", v -> { if (mSelMode) exitSel(); else enterSel(); mGridView.invalidate(); });
        row.addView(selectBtn);
        mAlbumButton = toolButton("Album ▾", v -> pickAlbum());
        mAlbumButton.setMaxWidth(dp(180));
        mAlbumButton.setSingleLine(true);
        mAlbumButton.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(mAlbumButton);
        mHeader.addView(row);

        mSearch = new android.widget.EditText(this);
        mSearch.setHint("⌕  Cerca: persone, cibo, \"tramonto al mare\", testo, mesi");
        mSearch.setSingleLine(true);
        mSearch.setTextColor(Color.WHITE);
        mSearch.setHintTextColor(MUTED);
        mSearch.setTextSize(15);
        mSearch.setBackground(glass(GLASS, 22));
        mSearch.setPadding(dp(18), dp(10), dp(18), dp(10));
        mSearch.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        mSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void afterTextChanged(android.text.Editable e) {
                mQuery = e.toString();
                mMain.removeCallbacks(mFilterRun);
                mMain.postDelayed(mFilterRun, 180);
                mMain.removeCallbacks(mClipRun);
                mMain.postDelayed(mClipRun, 420);
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.setMargins(dp(14), dp(4), dp(14), dp(8));
        mSearch.setMinHeight(dp(46));
        mGridPage.setFocusableInTouchMode(true);
        mHeader.addView(mSearch, slp);
        mSearch.setOnEditorActionListener((view, id, event) -> {
            if (id != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return false;
            mMain.removeCallbacks(mFilterRun);
            filter();
            android.view.inputmethod.InputMethodManager keyboard =
                    getSystemService(android.view.inputmethod.InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(view.getWindowToken(), 0);
            view.clearFocus();
            return true;
        });
        HorizontalScrollView chipsScroll = new HorizontalScrollView(this);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filters = new LinearLayout(this);
        filters.setPadding(dp(11), 0, dp(11), dp(10));
        String[] labels = {"Tutti", "Foto", "Video", "♥ Preferiti", "RAW"};
        for (int i = 0; i < labels.length; i++) {
            final int type = i;
            TextView tab = chip(labels[i], v -> {
                if (mMediaFilter == type) return;
                mMediaFilter = type;
                exitSel();
                updateMediaTabs();
                filter();
                mGridView.scrollToTop();
            });
            mMediaTabs[i] = tab;
            filters.addView(tab);
        }
        updateMediaTabs();
        chipsScroll.addView(filters);
        mHeader.addView(chipsScroll);
        mGridPage.addView(mHeader, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        mEmpty = new TextView(this);
        mEmpty.setTextColor(0xFFBBBBBB); mEmpty.setTextSize(16); mEmpty.setGravity(Gravity.CENTER);
        mEmpty.setPadding(dp(32), dp(32), dp(32), dp(32));
        mEmpty.setVisibility(View.GONE);
        mGridPage.addView(mEmpty, new FrameLayout.LayoutParams(-1, -1));

        // barra della selezione: pillola di vetro in basso
        mSelBar = new LinearLayout(this);
        mSelBar.setOrientation(LinearLayout.HORIZONTAL);
        mSelBar.setGravity(Gravity.CENTER_VERTICAL);
        mSelBar.setBackground(glass(GLASS_STRONG, 28));
        mSelBar.setPadding(dp(14), dp(6), dp(8), dp(6));
        mSelBar.setVisibility(View.GONE);
        mSelBar.setElevation(dp(6));
        mSelCount = new TextView(this);
        mSelCount.setTextColor(Color.WHITE); mSelCount.setTextSize(15);
        mSelCount.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        mSelBar.addView(mSelCount, new LinearLayout.LayoutParams(0, -2, 1));
        mSelAll = selBtn("Seleziona tutti", v -> toggleSelectAll());
        mSelBar.addView(mSelAll);
        mSelBar.addView(selBtn("♥", v -> favSelected()));
        mSelBar.addView(selBtn("Condividi", v -> shareSelected()));
        mSelBar.addView(selBtn("Migliora", v -> enhanceSelected()));
        mSelBar.addView(selBtn("Elimina", v -> deleteSelected()));
        mSelBar.addView(selBtn("✕", v -> exitSel()));
        HorizontalScrollView selScroll = new HorizontalScrollView(this);
        selScroll.setHorizontalScrollBarEnabled(false);
        selScroll.setFillViewport(true);
        selScroll.addView(mSelBar, new FrameLayout.LayoutParams(-1, -2));
        FrameLayout.LayoutParams sblp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        sblp.setMargins(dp(12), 0, dp(12), dp(14));
        mGridPage.addView(selScroll, sblp);
        mSelWrap = selScroll;
        mRoot.addView(mGridPage);

        // --- visore
        mViewer = new FrameLayout(this);
        mViewer.setVisibility(View.GONE);
        mViewerBg = new View(this);
        mViewerBg.setBackgroundColor(Color.BLACK);
        mViewer.addView(mViewerBg, new FrameLayout.LayoutParams(-1, -1));
        mPhoto = new Q5qPhotoView(this, mPhotoHost);
        mViewer.addView(mPhoto, new FrameLayout.LayoutParams(-1, -1));
        mVideo = new VideoView(this);
        mVideo.setVisibility(View.GONE);
        mViewer.addView(mVideo, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        mTopBar = new LinearLayout(this);
        mTopBar.setOrientation(LinearLayout.HORIZONTAL);
        mTopBar.setGravity(Gravity.CENTER_VERTICAL);
        mTopBar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0x99080610, 0x33080610}));
        mTopBar.setPadding(dp(6), dp(6), dp(12), dp(8));
        TextView back = new TextView(this);
        back.setText("‹"); back.setTextColor(Color.WHITE); back.setTextSize(34); back.setGravity(Gravity.CENTER);
        back.setPadding(dp(14), 0, dp(14), dp(4));
        back.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, surface(Color.WHITE, 22)));
        back.setContentDescription("Indietro");
        back.setOnClickListener(v -> mBack.onBackInvoked());
        mTopBar.addView(back);
        LinearLayout tt = new LinearLayout(this);
        tt.setOrientation(LinearLayout.VERTICAL);
        mTitle = new TextView(this);
        mTitle.setTextColor(Color.WHITE); mTitle.setTextSize(16); mTitle.setSingleLine(true);
        mTitle.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        mSubTitle = new TextView(this);
        mSubTitle.setTextColor(0xffcfc8dc); mSubTitle.setTextSize(12.5f); mSubTitle.setSingleLine(true);
        mSubTitle.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        tt.addView(mTitle); tt.addView(mSubTitle);
        mTopBar.addView(tt, new LinearLayout.LayoutParams(0, -2, 1));
        mFavButton = new TextView(this);
        mFavButton.setText("♡"); mFavButton.setTextColor(Color.WHITE); mFavButton.setTextSize(25);
        mFavButton.setPadding(dp(12), 0, dp(12), 0);
        mFavButton.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, surface(Color.WHITE, 22)));
        mFavButton.setContentDescription("Preferito");
        mFavButton.setOnClickListener(v -> toggleFav(cur()));
        mTopBar.addView(mFavButton);
        TextView infoBtn = new TextView(this);
        infoBtn.setText("ⓘ"); infoBtn.setTextColor(Color.WHITE); infoBtn.setTextSize(23);
        infoBtn.setPadding(dp(12), 0, dp(8), 0);
        infoBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), null, surface(Color.WHITE, 22)));
        infoBtn.setContentDescription("Informazioni");
        infoBtn.setOnClickListener(v -> toggleInfo());
        mTopBar.addView(infoBtn);
        mViewer.addView(mTopBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        mBottomBar = new LinearLayout(this);
        mBottomBar.setOrientation(LinearLayout.VERTICAL);
        mBottomBar.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0x99080610, 0x33080610}));
        mBottomBar.setPadding(0, dp(6), 0, dp(8));
        mToolScroll = new HorizontalScrollView(this);
        mToolScroll.setHorizontalScrollBarEnabled(false);
        mTools = new LinearLayout(this);
        mTools.setOrientation(LinearLayout.HORIZONTAL);
        mTools.setPadding(dp(8), 0, dp(8), 0);
        mToolScroll.setFillViewport(true);
        mToolScroll.addView(mTools);
        mAutoScroll = new HorizontalScrollView(this);   // q5q_galqr
        mAutoScroll.setHorizontalScrollBarEnabled(false);
        mAutoScroll.setVisibility(View.GONE);
        mAuto = new LinearLayout(this);
        mAuto.setOrientation(LinearLayout.HORIZONTAL);
        mAuto.setPadding(dp(8), 0, dp(8), dp(6));
        mAutoScroll.addView(mAuto);
        mBottomBar.addView(mAutoScroll);
        mBottomBar.addView(mToolScroll);
        mResultBar = new LinearLayout(this);
        mResultBar.setOrientation(LinearLayout.HORIZONTAL);
        mResultBar.setGravity(Gravity.CENTER);
        mResultBar.setVisibility(View.GONE);
        mBottomBar.addView(mResultBar);
        mViewer.addView(mBottomBar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        mTopBar.setTag(mBottomBar);

        buildAdjustPanel();
        buildInfoPanel();

        mBusy = new LinearLayout(this);
        mBusy.setOrientation(LinearLayout.VERTICAL);
        mBusy.setGravity(Gravity.CENTER);
        mBusy.setBackgroundColor(0x99000000);
        mBusy.setClickable(true);
        mBusy.setVisibility(View.GONE);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(glass(GLASS_STRONG, 26));
        card.setPadding(dp(28), dp(24), dp(28), dp(22));
        card.addView(new ProgressBar(this));
        mBusyText = new TextView(this);
        mBusyText.setTextColor(Color.WHITE); mBusyText.setTextSize(15); mBusyText.setGravity(Gravity.CENTER);
        mBusyText.setPadding(0, dp(12), 0, 0);
        card.addView(mBusyText);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
        clp.setMargins(dp(32), 0, dp(32), 0);
        mBusy.addView(card, clp);
        mViewer.addView(mBusy, new FrameLayout.LayoutParams(-1, -1));
        mRoot.addView(mViewer);

        // barre di sistema: tutto a schermo intero, le barre di vetro rispettano bordi e fotocamera frontale
        mRoot.setOnApplyWindowInsetsListener((v, ins) -> {
            android.graphics.Insets s = ins.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            mInsetTop = s.top; mInsetBottom = s.bottom; mInsetLeft = s.left; mInsetRight = s.right;
            mHeader.setPadding(s.left, s.top, s.right, 0);
            ((FrameLayout.LayoutParams) mSelWrap.getLayoutParams()).bottomMargin = dp(14) + s.bottom;
            mSelWrap.requestLayout();
            mTopBar.setPadding(dp(6) + s.left, dp(6) + s.top, dp(12) + s.right, dp(8));
            mBottomBar.setPadding(s.left, dp(6), s.right, dp(8) + s.bottom);
            mMain.post(this::updateGridInsets);
            return ins;
        });
        mHeader.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> { if (b - t != ob - ot) updateGridInsets(); });
        View.OnLayoutChangeListener barsChanged = (v, l, t, r, b, ol, ot, or, ob) -> updatePhotoGlass();
        mTopBar.addOnLayoutChangeListener(barsChanged);
        mBottomBar.addOnLayoutChangeListener(barsChanged);
        setContentView(mRoot);
        mRoot.post(() -> mPhoto.setMaxPreview(Math.max(2048, Math.round(Math.max(mRoot.getWidth(), mRoot.getHeight()) * 1.25f))));
    }

    private View mSelWrap;
    private TextView mSelAll;

    private void updateGridInsets() {
        if (mGridView == null) return;
        int top = mHeader.getHeight();
        int bottom = mInsetBottom + (mSelMode ? dp(78) : dp(8));
        mGridView.setInsets(top, bottom, Math.max(mInsetLeft, mInsetRight), top, mSelMode ? dp(78) + mInsetBottom : mInsetBottom);
        mGridView.invalidate();
    }

    private void updatePhotoGlass() {
        if (mPhoto == null) return;
        boolean show = !mBarsHidden && mViewer.getVisibility() == View.VISIBLE;
        mPhoto.setGlass(show ? mTopBar.getHeight() : 0, show ? mBottomBar.getHeight() : 0);
    }

    // ============================================================================================ libreria

    private void reload(boolean openExternal) {
        mLibraryLoad.execute(() -> {
            loadIndex();                                   // categorie IA gia' calcolate
            List<Item> list = query();
            mMain.post(() -> {
                if (mDestroyed) return;
                mAll.clear(); mAll.addAll(list);
                rebuildAlbums();
                startIndexer();
                Item shown = mViewer.getVisibility() == View.VISIBLE ? cur() : null;
                long curId = shown != null ? shown.id : -1;
                String curPath = shown != null ? shown.data : null;
                filter();
                if (mExternalPath != null && shown != null && shown.id < 0) {
                    // apertura veloce dalla fotocamera: ora la foto e' nella libreria, si scorre alle altre
                    int p = indexOfPath(mExternalPath);
                    if (p < 0) { mAlbum = null; mMediaFilter = 0; mAlbumButton.setText(albumName()); updateMediaTabs(); filter(); p = indexOfPath(mExternalPath); }
                    if (p >= 0) { mPos = p; mPhoto.moved(p); updateViewerChrome(); }
                    else { mShown.clear(); mShown.add(shown); mGridView.dataChanged(); }   // non ancora indicizzata
                } else if (openExternal && mExternalUri != null) {
                    int p = findExternal();
                    if (p >= 0) openViewer(p, null); else openExternalOnly();
                } else if (mViewer.getVisibility() == View.VISIBLE && (curId >= 0 || curPath != null)) {
                    int p = curId >= 0 ? indexOfId(curId) : indexOfPath(curPath);
                    if (p >= 0) { if (p != mPos) { mPos = p; mPhoto.moved(p); } }
                    else if (mResult == null) closeViewer();
                }
            });
        });
    }

    private int indexOfPath(String path) {
        if (path == null) return -1;
        for (int i = 0; i < mShown.size(); i++) if (path.equals(mShown.get(i).data)) return i;
        return -1;
    }

    /** elenco del selettore: Tutte, categorie IA (se trovate), Fotocamera, poi gli album per numero di elementi */
    private void rebuildAlbums() {
        Map<String, Integer> cnt = new LinkedHashMap<>();
        int[] cat = new int[CATS.length];
        for (Item it : mAll) {
            if (it.bucket != null) cnt.merge(it.bucket, 1, Integer::sum);
            Integer bits = mCat.get(it.id);
            if (bits != null) for (int k = 0; k < CATS.length; k++) if ((bits & (1 << k)) != 0) cat[k]++;
        }
        List<Map.Entry<String, Integer>> es = new ArrayList<>(cnt.entrySet());
        es.sort((a, c) -> {
            if (a.getKey().equals("Camera")) return -1;
            if (c.getKey().equals("Camera")) return 1;
            return c.getValue() - a.getValue();
        });
        mAlbums.clear(); mAlbums.add(null);
        List<String> labels = new ArrayList<>();
        labels.add("Tutte (" + mAll.size() + ")");
        for (int k = 0; k < CATS.length; k++) {
            if (cat[k] == 0 && !("#cat:" + k).equals(mAlbum)) continue;
            mAlbums.add("#cat:" + k);
            labels.add("\u2728 " + CATS[k] + " (" + cat[k] + ")");
        }
        for (Map.Entry<String, Integer> e : es) {
            mAlbums.add(e.getKey());
            labels.add((e.getKey().equals("Camera") ? "Fotocamera" : e.getKey()) + " (" + e.getValue() + ")");
        }
        mAlbumLabels.clear();
        mAlbumLabels.addAll(labels);
        if (mAlbum != null && !mAlbums.contains(mAlbum)) {
            mAlbum = null;
            filter();
        }
        mAlbumButton.setText(albumName());
    }

    // ============================================================================================ IA: categorie

    /** categorie riconosciute dalla NPU (MobileNet, classi ImageNet) e dal rilevatore di volti di Android */
    private static final String[] CATS = {"Persone", "Animali", "Cibo", "Paesaggi", "Veicoli", "Testi e schermi"};
    private final Map<Long, Integer> mCat = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean mIndexing;
    private boolean mCatLoaded;

    private static int imagenetCat(int c) {
        if (c >= 0 && c <= 397) return 1;                                   // animali (pesci, uccelli, cani, gatti...)
        if (c >= 923 && c <= 969) return 2;                                 // cibo, frutta, piatti, bevande
        if (c >= 970 && c <= 980) return 3;                                 // montagne, scogliere, laghi, mare, valli
        switch (c) {
            case 403: case 404: case 407: case 436: case 444: case 466: case 468: case 472: case 484: case 510:
            case 511: case 547: case 554: case 565: case 573: case 576: case 609: case 625: case 627: case 628:
            case 656: case 661: case 665: case 670: case 671: case 705: case 717: case 724: case 751: case 779:
            case 780: case 814: case 817: case 820: case 829: case 833: case 864: case 867: case 871: case 874:
            case 895: case 908: case 914:
                return 4;                                                   // auto, moto, bici, treni, navi, aerei
            case 446: case 527: case 549: case 620: case 664: case 782: case 851: case 916: case 917: case 921: case 922:
                return 5;                                                   // libri, menu', siti, schermi, documenti
            default: return -1;
        }
    }

    private File indexFile() { return new File(getFilesDir(), "q5q_ai_index2.txt"); }      // id bit classe
    private File ocrFile() { return new File(getFilesDir(), "q5q_ocr_index.txt"); }        // id \t testo
    /** classe ImageNet principale di ogni foto (per cercare "cane", "pizza", "treno"...) */
    private final Map<Long, Integer> mTop = new java.util.concurrent.ConcurrentHashMap<>();
    /** testo letto nelle foto (OCR), minuscolo e senza accenti */
    private final Map<Long, String> mOcr = new java.util.concurrent.ConcurrentHashMap<>();
    /** q5q_clip: vettore CLIP (512 numeri) di ogni foto e video, per la ricerca con frasi */
    private final Map<Long, float[]> mClip = new java.util.concurrent.ConcurrentHashMap<>();
    private File clipFile() { return new File(getFilesDir(), "q5q_clip_index.bin"); }   // id, n, n x fp16
    private volatile float[] mClipQ;                    // vettore della frase cercata
    private volatile String mClipFor = "";              // frase a cui si riferisce mClipQ
    private volatile boolean mClipBusy;
    private final ExecutorService mClipExec = Executors.newSingleThreadExecutor();
    private final Map<Long, Float> mScore = new java.util.HashMap<>();
    private volatile String mNoChange;                  // messaggio di uno strumento che non ha cambiato la foto

    private void loadClip() {
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(
                new java.io.FileInputStream(clipFile()), 1 << 16))) {
            while (true) {
                long id = in.readLong();
                int n = in.readUnsignedShort();
                float[] v = new float[n];
                for (int i = 0; i < n; i++) v[i] = android.util.Half.toFloat(in.readShort());
                mClip.put(id, v);
            }
        } catch (java.io.EOFException ignored) {
        } catch (Throwable ignored) { }
    }

    private boolean clipMissing() {
        if (!Q5qClip.imagesAvailable()) return false;
        for (Item it : mAll) if (!mClip.containsKey(it.id)) return true;
        return false;
    }

    private void loadIndex() {
        if (mCatLoaded) return;
        mCatLoaded = true;
        loadClip();
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(indexFile()))) {
            String l;
            while ((l = r.readLine()) != null) {
                String[] f = l.trim().split(" ");
                if (f.length >= 2) try {
                    long id = Long.parseLong(f[0]);
                    mCat.put(id, Integer.parseInt(f[1]));
                    if (f.length >= 3) mTop.put(id, Integer.parseInt(f[2]));
                } catch (NumberFormatException ignored) { }
            }
        } catch (Throwable ignored) { }
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(ocrFile()))) {
            String l;
            while ((l = r.readLine()) != null) {
                int tb = l.indexOf('\t');
                if (tb > 0) try { mOcr.put(Long.parseLong(l.substring(0, tb)), l.substring(tb + 1)); }
                catch (NumberFormatException ignored) { }
            }
        } catch (Throwable ignored) { }
    }

    /** minuscolo, senza accenti e simboli: per confrontare testi */
    private static final java.util.regex.Pattern MARKS = java.util.regex.Pattern.compile("\\p{M}+");
    private static final java.util.regex.Pattern SEARCH_SEPARATORS = java.util.regex.Pattern.compile("[^a-z0-9]+");

    static String norm(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s.toLowerCase(Locale.ITALY), java.text.Normalizer.Form.NFD);
        return SEARCH_SEPARATORS.matcher(MARKS.matcher(n).replaceAll("")).replaceAll(" ").trim();
    }

    private void saveOcr(long id, String text) {
        String t = norm(text);
        mOcr.put(id, t);
        try (java.io.FileWriter fw = new java.io.FileWriter(ocrFile(), true)) { fw.write(id + "\t" + t + "\n"); }
        catch (Throwable ignored) { }
    }

    /** analisi in sottofondo delle foto non ancora viste (dalla piu' recente), qualche decina di ms ciascuna */
    private void startIndexer() {
        if (mIndexing) return;
        final List<Item> todo = new ArrayList<>();
        for (Item it : mAll) if (!it.video && !mCat.containsKey(it.id)) todo.add(it);
        if (todo.isEmpty() && !clipMissing()) return;
        mIndexing = true;
        final List<Item> library = new ArrayList<>(mAll);
        Thread t = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            int done = 0;
            long t0 = System.currentTimeMillis();
            try (java.io.FileWriter fw = new java.io.FileWriter(indexFile(), true)) {
                for (Item it : todo) {
                    if (mDestroyed) break;
                        q5qWaitIdle();   // q5q_idlegate
                    int[] r = classify(it.uri);
                    if (r == null) continue;
                    mCat.put(it.id, r[0]);
                    mTop.put(it.id, r[1]);
                    fw.write(it.id + " " + r[0] + " " + r[1] + "\n");
                    done++;
                    if (done % 40 == 0) {
                        fw.flush();
                        mMain.post(() -> { if (!mDestroyed) rebuildAlbums(); });
                    }
                }
            } catch (Throwable e) { Log.w(TAG, "indice IA", e); }
            Log.i(TAG, "IA: " + done + " foto analizzate in " + (System.currentTimeMillis() - t0) + " ms (scena su "
                    + (Q5qNpu.onNpu("scene") ? "NPU" : "CPU") + ")");
            // q5q_ocr: testo delle foto con scritte (screenshot, documenti, insegne): al massimo 150 per volta
            if (Q5qOcr.available()) {
                int ocrDone = 0;
                long t1 = System.currentTimeMillis();
                for (Item it : library) {
                    if (mDestroyed || ocrDone >= 150) break;
                    if (it.video || mOcr.containsKey(it.id)) continue;
                    Integer b = mCat.get(it.id);
                    boolean texty = (b != null && (b & (1 << 5)) != 0) || (it.bucket != null && it.bucket.toLowerCase(Locale.ROOT).contains("screenshot"));
                    if (!texty) continue;
                    q5qWaitIdle();
                    if (mDestroyed) break;
                    try {
                        Bitmap bm = decode(it.uri, 4_000_000L, 2400);
                        if (bm == null) continue;
                        int w = bm.getWidth(), h = bm.getHeight();
                        int[] px = new int[w * h];
                        bm.getPixels(px, 0, w, 0, 0, w, h);
                        bm.recycle();
                        String txt = Q5qOcr.read(px, w, h);
                        if (txt == null) break;
                        saveOcr(it.id, txt);
                        ocrDone++;
                    } catch (Throwable e) { Log.w(TAG, "ocr", e); }
                }
                if (ocrDone > 0) Log.i(TAG, "OCR: " + ocrDone + " foto lette in " + (System.currentTimeMillis() - t1) + " ms");
            }
            // q5q_clip: vettori per la ricerca con frasi (tutte le foto e i video, dai piu' recenti), ~40 ms l'uno
            if (Q5qClip.imagesAvailable() && Q5qNpu.enabled()) {
                if (Q5qClip.available() && Q5qTranslate.available()) {
                    try { Q5qTranslate.translate(this, "ciao", "it", "en", 1); } catch (Throwable ignored) { }  // modello it->en in sottofondo
                }
                int cd = 0;
                long t2 = System.currentTimeMillis();
                try (java.io.DataOutputStream out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(
                        new java.io.FileOutputStream(clipFile(), true), 1 << 16))) {
                    for (Item it : library) {
                        if (mDestroyed) break;
                        q5qWaitIdle();   // q5q_idlegate
                        if (mClip.containsKey(it.id)) continue;
                        Bitmap th;
                        try { th = getContentResolver().loadThumbnail(it.uri, new Size(320, 320), null); }
                        catch (Throwable e) { continue; }
                        if (th == null) continue;
                        int tw = th.getWidth(), thh = th.getHeight();
                        int[] tp = new int[tw * thh];
                        th.getPixels(tp, 0, tw, 0, 0, tw, thh);
                        th.recycle();
                        float[] e = Q5qClip.image(tp, tw, thh);
                        if (e == null) break;                    // rete non pronta: si riprova alla prossima apertura
                        mClip.put(it.id, e);
                        out.writeLong(it.id);
                        out.writeShort(e.length);
                        for (float v : e) out.writeShort(android.util.Half.toHalf(v));
                        if (++cd % 50 == 0) out.flush();
                    }
                } catch (Throwable e) { Log.w(TAG, "indice CLIP", e); }
                if (cd > 0) Log.i(TAG, "CLIP: " + cd + " foto indicizzate in " + (System.currentTimeMillis() - t2) + " ms ("
                        + (Q5qNpu.onNpu("clip_img") ? "NPU" : "CPU") + ")");
            }
            mIndexing = false;
            // q5q_npuwarm: finita l'indicizzazione, le reti di "Migliora" si preparano da sole in sottofondo (una volta sola)
            try { if (!mDestroyed) Q5qNpu.warmUncachedAsync("deblur", "depth", "sr", "denoise"); } catch (Throwable ignored) { }
            mMain.post(() -> { if (!mDestroyed) rebuildAlbums(); });
        }, "q5q-gal-ai");
        t.start();
    }

    /** {bit delle categorie, classe principale (-1 = nessuna)} di una foto; null = non leggibile */
    private int[] classify(Uri u) {
        Bitmap th;
        try { th = getContentResolver().loadThumbnail(u, new Size(512, 512), null); }
        catch (Throwable e) { return null; }
        if (th == null) return null;
        int bits = 0, top = -1;
        try {
            // volti (rilevatore di Android, su RGB565 a larghezza pari)
            Bitmap f = th.copy(Bitmap.Config.RGB_565, false);
            int fw = f.getWidth() & ~1;
            if (fw != f.getWidth()) { Bitmap c = Bitmap.createBitmap(f, 0, 0, fw, f.getHeight()); f.recycle(); f = c; }
            android.media.FaceDetector.Face[] faces = new android.media.FaceDetector.Face[4];
            int n = new android.media.FaceDetector(f.getWidth(), f.getHeight(), 4).findFaces(f, faces);
            for (int i = 0; i < n; i++)
                if (faces[i] != null && faces[i].confidence() >= 0.4f && faces[i].eyesDistance() > f.getWidth() * 0.025f) { bits |= 1; break; }
            f.recycle();
        } catch (Throwable ignored) { }
        try {
            int w = th.getWidth(), h = th.getHeight();
            int[] px = new int[w * h];
            th.getPixels(px, 0, w, 0, 0, w, h);
            float[] p = Q5qNpu.classify(px, w, h, "scene");
            if (p != null && p.length >= 1000) {
                float[] sum = new float[CATS.length];
                int best = 0;
                for (int c = 0; c < 1000; c++) {
                    if (p[c] > p[best]) best = c;
                    int k = imagenetCat(c);
                    if (k > 0) sum[k] += p[c];
                }
                for (int k = 1; k < CATS.length; k++) if (sum[k] >= 0.35f) bits |= 1 << k;
                int kb = imagenetCat(best);
                if (kb > 0 && p[best] >= 0.2f) bits |= 1 << kb;
                if (p[best] >= 0.15f) top = best;
            }
        } catch (Throwable e) { Log.w(TAG, "scena", e); }
        th.recycle();
        return new int[]{bits, top};
    }

    private final Runnable mFilterRun = () -> { if (!mDestroyed) filter(); };

    private int indexOfId(long id) {
        for (int i = 0; i < mShown.size(); i++) if (mShown.get(i).id == id) return i;
        return -1;
    }

    /** foto aperta da un'altra app: se e' nella libreria la mostro li' (si scorre alle altre) */
    private int findExternal() {
        try {
            if ("media".equals(mExternalUri.getAuthority())) {
                long id = ContentUris.parseId(mExternalUri);
                mAlbum = null;
                mMediaFilter = 0;
                mAlbumButton.setText(albumName());
                updateMediaTabs();
                if (mSearch.length() > 0) mSearch.setText("");
                filter();
                return indexOfId(id);
            }
        } catch (Throwable ignored) { }
        return -1;
    }

    // ============================================================================================ ricerca

    private String mQuery = "";
    private android.widget.EditText mSearch;

    /** parole -> classi ImageNet (intervalli) per la ricerca */
    private static final Object[][] WORDS = {
            {new String[]{"cane", "cani", "cagnolino"}, new int[]{151, 268}},
            {new String[]{"gatto", "gatti", "gattino"}, new int[]{281, 285}},
            {new String[]{"uccello", "uccelli"}, new int[]{7, 24, 80, 100, 127, 146}},
            {new String[]{"pesce", "pesci"}, new int[]{0, 6, 389, 397}},
            {new String[]{"cavallo", "cavalli"}, new int[]{339, 339}},
            {new String[]{"pizza"}, new int[]{963, 963}},
            {new String[]{"gelato"}, new int[]{928, 928}},
            {new String[]{"caffe", "cappuccino"}, new int[]{967, 967}},
            {new String[]{"vino"}, new int[]{966, 966}},
            {new String[]{"panino", "hamburger"}, new int[]{933, 933}},
            {new String[]{"frutta"}, new int[]{948, 957}},
            {new String[]{"fiore", "fiori"}, new int[]{985, 985}},
            {new String[]{"montagna", "montagne", "alpi"}, new int[]{970, 970, 980, 980}},
            {new String[]{"mare", "spiaggia"}, new int[]{973, 973, 977, 978}},
            {new String[]{"lago"}, new int[]{975, 975}},
            {new String[]{"auto", "macchina", "macchine"}, new int[]{436, 436, 468, 468, 511, 511, 609, 609, 627, 627, 656, 656, 717, 717, 751, 751, 817, 817}},
            {new String[]{"moto", "scooter"}, new int[]{665, 665, 670, 670}},
            {new String[]{"bici", "bicicletta"}, new int[]{444, 444, 671, 671}},
            {new String[]{"treno", "treni", "tram"}, new int[]{466, 466, 547, 547, 565, 565, 705, 705, 820, 820, 829, 829}},
            {new String[]{"aereo", "aerei"}, new int[]{404, 404, 895, 895, 908, 908}},
            {new String[]{"barca", "nave", "navi", "barche"}, new int[]{472, 472, 484, 484, 510, 510, 554, 554, 576, 576, 625, 625, 628, 628, 724, 724, 780, 780, 814, 814, 833, 833, 871, 871, 914, 914}},
            {new String[]{"computer", "pc", "portatile"}, new int[]{527, 527, 620, 620, 664, 664}},
            {new String[]{"telefono", "cellulare"}, new int[]{487, 487}},
            {new String[]{"libro", "libri"}, new int[]{921, 921}},
    };
    private static final String[][] CAT_WORDS = {
            {"persone", "persona", "gente", "viso", "visi", "volto", "volti", "selfie", "ritratto", "amici"},
            {"animali", "animale"},
            {"cibo", "mangiare", "piatto", "piatti", "cena", "pranzo", "colazione", "dolce", "dolci"},
            {"paesaggi", "paesaggio", "natura", "panorama", "valle", "scogliera"},
            {"veicoli", "veicolo", "mezzi"},
            {"testo", "testi", "documento", "documenti", "schermo", "schermi", "screenshot", "scritte"},
    };
    private static final String[] MONTHS = {"gennaio", "febbraio", "marzo", "aprile", "maggio", "giugno", "luglio",
            "agosto", "settembre", "ottobre", "novembre", "dicembre"};

    private boolean matches(Item it, String word) {
        if (word.isEmpty()) return true;
        Integer bits = mCat.get(it.id), top = mTop.get(it.id);
        for (int k = 0; k < CAT_WORDS.length; k++)
            for (String w : CAT_WORDS[k]) if (w.equals(word) && bits != null && (bits & (1 << k)) != 0) return true;
        for (Object[] e : WORDS)
            for (String w : (String[]) e[0])
                if (w.equals(word) && top != null) {
                    int[] r = (int[]) e[1];
                    for (int i = 0; i + 1 < r.length; i += 2) if (top >= r[i] && top <= r[i + 1]) return true;
                }
        if (word.equals(it.year) || word.equals(it.month)
                || it.searchBucket.contains(word) || it.searchName.contains(word)) return true;
        if (word.equals("fotocamera") && "Camera".equals(it.bucket)) return true;
        if (word.equals("video") && it.video) return true;
        String o = mOcr.get(it.id);
        return o != null && word.length() >= 3 && (" " + o + " ").contains(word);
    }

    /** q5q_clip: la frase cercata diventa un vettore (traduzione in inglese + CLIP), poi si rifiltra */
    private final Runnable mClipRun = () -> {
        final String q = mQuery.trim();
        if (q.length() < 3 || mClip.isEmpty() || !Q5qClip.available() || !Q5qNpu.enabled()) {
            mClipQ = null; mClipFor = ""; return;
        }
        if (q.equals(mClipFor) && mClipQ != null) return;
        mClipBusy = true;
        mClipExec.execute(() -> {
            if (!q.equals(mQuery.trim())) { mClipBusy = false; return; }
            long t0 = System.currentTimeMillis();
            String en = Q5qClip.english(this, q);
            float[] e = Q5qClip.text("a photo of " + en);
            Log.i(TAG, "ricerca IA: \"" + q + "\" -> \"" + en + "\" in " + (System.currentTimeMillis() - t0) + " ms"
                    + (e == null ? " (rete non pronta)" : ""));
            mMain.post(() -> {
                mClipBusy = false;
                if (mDestroyed || !q.equals(mQuery.trim())) return;
                mClipQ = e; mClipFor = q;
                filter();
            });
        });
    };

    private void filter() {
        mShown.clear();
        String[] words = norm(mQuery).split(" ");
        int catBit = mAlbum != null && mAlbum.startsWith("#cat:") ? 1 << Integer.parseInt(mAlbum.substring(5)) : 0;
        final float[] cq = mClipQ != null && mClipFor.equals(mQuery.trim()) ? mClipQ : null;
        mScore.clear();
        float best = -1;
        if (cq != null) for (Item it : mAll) {
            float[] v = mClip.get(it.id);
            if (v == null) continue;
            float s = Q5qClip.dot(cq, v);
            mScore.put(it.id, s);
            if (s > best) best = s;
        }
        // somiglianza minima: assoluta (niente risultati a caso) e relativa al migliore
        final float thr = Math.max(0.215f, best - 0.065f);
        List<Item> clipOnly = new ArrayList<>();
        for (Item it : mAll) {
            if ((mMediaFilter == 1 && it.video) || (mMediaFilter == 2 && !it.video)) continue;
            if (mMediaFilter == 3 && !mFav.contains(it.id)) continue;
            if (mMediaFilter == 4 && !it.raw) continue;
            if (mMediaFilter != 4 && it.hiddenTwin) continue;
            boolean inAlbum;
            if (catBit != 0) { Integer b = mCat.get(it.id); inAlbum = b != null && (b & catBit) != 0; }
            else inAlbum = mAlbum == null || mAlbum.equals(it.bucket);
            if (!inAlbum) continue;
            boolean ok = true;
            for (String w : words) if (!matches(it, w)) { ok = false; break; }
            if (ok) mShown.add(it);
            else if (cq != null) { Float s = mScore.get(it.id); if (s != null && s >= thr) clipOnly.add(it); }
        }
        if (cq != null) {
            // con una frase: prima le foto piu' somiglianti (le corrispondenze esatte hanno un piccolo vantaggio)
            final java.util.Set<Long> exact = new java.util.HashSet<>();
            for (Item it : mShown) exact.add(it.id);
            List<Item> all = new ArrayList<>(mShown);
            clipOnly.sort((a, b) -> Float.compare(mScore.get(b.id), mScore.get(a.id)));
            all.addAll(clipOnly.size() > 400 ? clipOnly.subList(0, 400) : clipOnly);
            all.sort((a, b) -> {
                Float sa = mScore.get(a.id), sb = mScore.get(b.id);
                float va = (sa == null ? thr : sa) + (exact.contains(a.id) ? 0.04f : 0f);
                float vb = (sb == null ? thr : sb) + (exact.contains(b.id) ? 0.04f : 0f);
                return Float.compare(vb, va);
            });
            mShown.clear(); mShown.addAll(all);
        }
        mGridView.dataChanged();
        int count = mShown.size(), nv = 0;
        for (Item it : mShown) if (it.video) nv++;
        mCollectionCount.setText((count - nv) + (count - nv == 1 ? " foto" : " foto") + (nv > 0 ? "  ·  " + nv + (nv == 1 ? " video" : " video") : ""));
        updateSelCount();
        if (mShown.isEmpty() && hasPerm()) {
            mEmpty.setText(mQuery.isEmpty() ? (mMediaFilter == 2 ? "Nessun video" : mMediaFilter == 3 ? "Nessun preferito: tocca ♡ su una foto" : mMediaFilter == 4 ? "Nessun file RAW: in modalità Pro scegli Formato foto > RAW e JPEG" : "Nessuna foto") : (mClipBusy ? "Cerco con l'IA..." : "Nessun risultato per \"" + mQuery + "\""));
            mEmpty.setVisibility(View.VISIBLE);
        }
        else mEmpty.setVisibility(View.GONE);
    }

    private List<Item> query() {
        List<Item> out = new ArrayList<>();
        Uri files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL);
        String[] proj = {
                MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE,
                MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DURATION,
                MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATA};
        String sel = MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (" + MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
                + "," + MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")";
        java.util.Calendar captureDate = java.util.Calendar.getInstance();
        Map<String, Item> byBase = new java.util.HashMap<>();
        List<Item> raws = new ArrayList<>();
        try (Cursor c = getContentResolver().query(files, proj, sel, null, MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
            if (c == null) return out;
            while (c.moveToNext()) {
                Item it = new Item();
                it.id = c.getLong(0);
                it.video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
                it.uri = ContentUris.withAppendedId(it.video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, it.id);
                it.name = c.getString(2);
                it.bucket = c.getString(3);
                long taken = c.isNull(4) ? 0 : c.getLong(4);
                it.date = taken > 0 ? taken : c.getLong(5) * 1000L;
                it.modified = c.getLong(5);
                it.searchName = norm(it.name);
                it.searchBucket = norm(it.bucket);
                if (it.date > 0) {
                    captureDate.setTimeInMillis(it.date);
                    it.year = String.valueOf(captureDate.get(java.util.Calendar.YEAR));
                    it.month = MONTHS[captureDate.get(java.util.Calendar.MONTH)];
                }
                it.size = c.getLong(6); it.w = c.getInt(7); it.h = c.getInt(8);
                it.path = c.getString(9);
                it.dur = c.isNull(10) ? 0 : c.getLong(10);
                it.mime = c.getString(11);
                it.data = c.getString(12);
                String low = it.name != null ? it.name.toLowerCase(Locale.ROOT) : "";
                it.raw = low.endsWith(".dng") || (it.mime != null && it.mime.contains("dng"));
                String base = (it.path == null ? "" : it.path) + (low.lastIndexOf('.') > 0 ? low.substring(0, low.lastIndexOf('.')) : low);
                if (it.raw) raws.add(it); else if (!it.video) byBase.put(base, it);
                it.searchName = it.searchName + (it.raw ? " raw dng" : "");
                out.add(it);
            }
        } catch (Throwable t) { Log.w(TAG, "query", t); }
        // scatti Pro "RAW e JPEG": il DNG si nasconde dietro il suo JPEG (badge RAW), resta nel filtro RAW
        for (Item r : raws) {
            String low = r.name.toLowerCase(Locale.ROOT);
            String base = (r.path == null ? "" : r.path) + low.substring(0, low.lastIndexOf('.'));
            Item j = byBase.get(base);
            if (j != null) { j.rawTwin = r.id; r.hiddenTwin = true; }
        }
        Collections.sort(out, (a, b) -> Long.compare(b.date, a.date));
        return out;
    }

    // ============================================================================================ griglia (M499)

    /** miniature: 4 thread, prima quelle visibili, poi quelle verso cui si sta scorrendo */
    private final Object mQLock = new Object();
    private final ArrayList<Item> mQueue = new ArrayList<>();
    private final java.util.Set<String> mInFlight = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private volatile int mQEdge = 256;
    private boolean mInvalPosted;

    private void startThumbWorkers() {
        for (int k = 0; k < 4; k++) {
            Thread t = new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY + 2);
                while (!mDestroyed) {
                    Item it;
                    synchronized (mQLock) {
                        while (mQueue.isEmpty() && !mDestroyed) { try { mQLock.wait(); } catch (InterruptedException e) { return; } }
                        if (mDestroyed) return;
                        it = mQueue.remove(0);
                    }
                    String key = thumbnailKey(it, 0);
                    if (!mInFlight.add(key)) continue;
                    try { loadThumb(it, mQEdge, key); } finally { mInFlight.remove(key); }
                }
            }, "q5q-gal-thumb" + k);
            t.setDaemon(true);
            t.start();
        }
    }

    private void loadThumb(Item it, int edge, String key) {
        Bitmap old = mCache.get(key);
        if (old != null && Math.max(old.getWidth(), old.getHeight()) >= edge * 0.75f) return;
        Bitmap loaded = null;
        try { loaded = getContentResolver().loadThumbnail(it.uri, new Size(edge, edge), null); }
        catch (Throwable unavailable) { }
        if (loaded == null && !it.video) {
            // miniatura di sistema non ancora pronta (foto appena scattata): la ricavo io
            try {
                android.graphics.ImageDecoder.Source src = it.data != null && new File(it.data).canRead()
                        ? android.graphics.ImageDecoder.createSource(new File(it.data))
                        : android.graphics.ImageDecoder.createSource(getContentResolver(), it.uri);
                loaded = android.graphics.ImageDecoder.decodeBitmap(src, (dec, info, s) -> {
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    float k = Math.min(1f, edge / (float) Math.min(w, h));
                    dec.setTargetSize(Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)));
                });
            } catch (Throwable ignored) { }
        }
        if (loaded == null || mDestroyed) return;
        mCache.put(key, loaded);
        mMain.post(() -> {
            if (mInvalPosted) return;
            mInvalPosted = true;
            mMain.post(() -> { mInvalPosted = false; if (!mDestroyed) mGridView.invalidate(); });
        });
    }

    private final Q5qGrid.Host mGridHost = new Q5qGrid.Host() {
        @Override public int count() { return mShown.size(); }
        @Override public long id(int i) { return mShown.get(i).id; }
        @Override public long date(int i) { return mShown.get(i).date; }
        @Override public boolean video(int i) { return mShown.get(i).video; }
        @Override public long dur(int i) { return mShown.get(i).dur; }
        @Override public boolean raw(int i) { Item it = mShown.get(i); return it.raw || it.rawTwin >= 0; }
        @Override public boolean fav(int i) { return mFav.contains(mShown.get(i).id); }
        @Override public boolean selected(int i) { return mSel.contains(mShown.get(i).id); }
        @Override public boolean selecting() { return mSelMode; }
        @Override public Bitmap thumb(int i, int edge) { return mCache.get(thumbnailKey(mShown.get(i), edge)); }
        @Override public void request(int first, int last, int edge, int dir) {
            mThumbEdge = edge; mQEdge = edge;
            int n = mShown.size();
            int span = last - first + 1;
            ArrayList<Item> want = new ArrayList<>(span * 4);
            addWanted(want, first, last, edge, 1);
            if (dir >= 0) { addWanted(want, last + 1, Math.min(n - 1, last + span * 2), edge, 1); addWanted(want, first - 1, Math.max(0, first - span / 2), edge, -1); }
            else { addWanted(want, first - 1, Math.max(0, first - span * 2), edge, -1); addWanted(want, last + 1, Math.min(n - 1, last + span / 2), edge, 1); }
            synchronized (mQLock) {
                mQueue.clear(); mQueue.addAll(want);
                if (!want.isEmpty()) mQLock.notifyAll();
            }
        }
        private void addWanted(ArrayList<Item> want, int a, int b, int edge, int step) {
            if (a < 0 || a >= mShown.size()) return;
            for (int i = a; step > 0 ? i <= b : i >= b; i += step) {
                if (i < 0 || i >= mShown.size()) break;
                Item it = mShown.get(i);
                Bitmap c = mCache.get(thumbnailKey(it, edge));
                if (c != null && Math.max(c.getWidth(), c.getHeight()) >= edge * 0.75f) continue;
                want.add(it);
            }
        }
        @Override public void onTap(int i, RectF onScreen) {
            if (mSelMode) { toggleSel(i); mGridView.invalidate(); return; }
            openViewer(i, onScreen);
        }
        @Override public void onLongPress(int i) {
            if (!mSelMode) enterSel();
            long id = mShown.get(i).id;
            if (!mSel.remove(id)) mSel.add(id);
            updateSelCount();
            mGridView.invalidate();
        }
        @Override public void onDragSelect(int i, boolean select) {
            if (i < 0 || i >= mShown.size()) return;
            long id = mShown.get(i).id;
            if (select) mSel.add(id); else mSel.remove(id);
            updateSelCount();
        }
        @Override public void onColumns(int cols) {
            getSharedPreferences("q5q_gal", 0).edit().putInt("cols_" + (getResources().getConfiguration().screenWidthDp >= 540 ? "w" : "n"), cols).apply();
        }
        @Override public void onScrolled(float y) { }
    };

    /** chiave della miniatura: la stessa foto a misure diverse occupa una sola voce (si tiene la piu' grande) */
    private static String thumbnailKey(Item item, int edge) {
        return item.uri + "|" + item.modified + "|" + item.size;
    }

    private static String dur(long ms) {
        long s = ms / 1000;
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    // ============================================================================================ visore (M499)

    private Item cur() {
        if (mPos >= 0 && mPos < mShown.size()) return mShown.get(mPos);
        return null;
    }

    /** foto da un'altra app che non e' nella libreria: visore senza scorrimento */
    private void openExternalOnly() {
        Item it = new Item();
        it.id = -1; it.uri = mExternalUri;
        String type = getIntent() != null ? getIntent().getType() : null;
        if (type == null) try { type = getContentResolver().getType(mExternalUri); } catch (Throwable ignored) { }
        it.video = type != null && type.startsWith("video");
        it.name = mExternalUri.getLastPathSegment();
        mShown.clear(); mShown.add(it);
        mGridView.dataChanged();
        openViewer(0, null);
    }

    private void openViewer(int pos) { openViewer(pos, null); }

    private void openViewer(int pos, RectF from) {
        if (pos < 0 || pos >= mShown.size()) return;
        mPos = pos;
        mViewer.setVisibility(View.VISIBLE);
        mViewerBg.setAlpha(from != null ? 0f : 1f);
        mBarsHidden = false;
        mTopBar.setAlpha(1f); mBottomBar.setAlpha(1f);
        mTopBar.setVisibility(View.VISIBLE); mBottomBar.setVisibility(View.VISIBLE);
        mPhoto.open(pos, from);
        updateViewerChrome();
        mMain.post(this::updatePhotoGlass);
        mGridPage.postDelayed(() -> { if (mViewer.getVisibility() == View.VISIBLE) mGridPage.setVisibility(View.INVISIBLE); }, 320);
    }

    private void closeViewer() {
        ++mViewerGeneration;
        stopVideo();
        autoClear();   // q5q_galqr
        if (mAdjustPanel.getVisibility() == View.VISIBLE) closeAdjust(false);
        mInfoPanel.setVisibility(View.GONE);
        mGridPage.setVisibility(View.VISIBLE);
        if (mPos >= 0) mGridView.scrollToItem(mPos);
        RectF to = mPos >= 0 ? mGridView.cellRect(mPos) : null;
        if (to != null && (to.bottom < mHeader.getHeight() || to.top > mRoot.getHeight())) to = null;
        showSystemBars(true);
        mTopBar.setVisibility(View.GONE); mBottomBar.setVisibility(View.GONE);
        mPhoto.setGlass(0, 0);
        mPhoto.animateExit(to, () -> {
            mViewer.setVisibility(View.GONE);
            mPhoto.closeAll();
            mShownBmp = null;
        });
        if (to == null) { mViewer.setVisibility(View.GONE); mPhoto.closeAll(); mShownBmp = null; }
    }

    private void step(int d) {
        if (mResult != null) return;
        int p = mPos + d;
        if (p < 0 || p >= mShown.size()) return;
        mPos = p;
        showCurrent();
    }

    /** ricarica la foto corrente nel visore (dopo eliminazione o salvataggio) */
    private void showCurrent() {
        if (cur() == null) return;
        mPhoto.open(mPos, null);
        updateViewerChrome();
    }

    private void updateViewerChrome() {
        final Item it = cur();
        if (it == null) return;
        mShownBmp = mPhoto.currentPreview();
        String when = it.date > 0 ? new SimpleDateFormat("EEEE d MMMM yyyy", Locale.ITALY).format(new Date(it.date)) : "";
        if (!when.isEmpty()) when = Character.toUpperCase(when.charAt(0)) + when.substring(1);
        mTitle.setText(when.isEmpty() ? (it.name != null ? it.name : "") : when);
        StringBuilder sub = new StringBuilder();
        if (it.date > 0) sub.append(new SimpleDateFormat("HH:mm", Locale.ITALY).format(new Date(it.date)));
        if (it.w > 0) sub.append(sub.length() > 0 ? "  ·  " : "").append(String.format(Locale.ITALY, "%.1f MP", it.w * (double) it.h / 1e6));
        if (it.size > 0) sub.append("  ·  ").append(String.format(Locale.ITALY, "%.1f MB", it.size / 1048576.0));
        if (it.raw || it.rawTwin >= 0) sub.append("  ·  RAW");
        if (it.video && it.dur > 0) sub.append("  ·  ").append(dur(it.dur));
        mSubTitle.setText(sub.toString());
        updateFavButton();
        buildTools(it);
        stopVideo();
        autoClear();
        if (mInfoPanel.getVisibility() == View.VISIBLE) fillInfo(it);
    }

    private void updateFavButton() {
        Item it = cur();
        boolean on = it != null && mFav.contains(it.id);
        mFavButton.setText(on ? "♥" : "♡");
        mFavButton.setTextColor(on ? 0xffff6b8b : Color.WHITE);
        mFavButton.setVisibility(it != null && it.id >= 0 ? View.VISIBLE : View.GONE);
    }

    private final Q5qPhotoView.Host mPhotoHost = new Q5qPhotoView.Host() {
        @Override public int count() { return mShown.size(); }
        @Override public String key(int i) { Item it = mShown.get(i); return it.id + "|" + it.data; }
        @Override public Uri uri(int i) { return mShown.get(i).uri; }
        @Override public String path(int i) { return mShown.get(i).data; }
        @Override public boolean video(int i) { return mShown.get(i).video; }
        @Override public Bitmap placeholder(int i) { Item it = mShown.get(i); return it.id >= 0 ? mCache.get(thumbnailKey(it, 0)) : null; }
        @Override public void onPage(int i) {
            mPos = i;
            updateViewerChrome();
        }
        @Override public void onTap() { showBars(mBarsHidden); }
        @Override public void onSwipeUp() { if (mInfoPanel.getVisibility() != View.VISIBLE) toggleInfo(); }
        @Override public void onDismissProgress(float f) {
            mViewerBg.setAlpha(f);
            if (!mBarsHidden) { mTopBar.setAlpha(f); mBottomBar.setAlpha(f); }
            if (f < 0.999f && mGridPage.getVisibility() != View.VISIBLE) mGridPage.setVisibility(View.VISIBLE);
        }
        @Override public void onDismiss() {
            if (mFromCamera || mAll.isEmpty()) { finish(); overridePendingTransition(0, android.R.anim.fade_out); return; }
            closeViewer();
        }
        @Override public void onPlay(int i) { playVideo(mShown.get(i)); }
        @Override public void onPreview(int i, Bitmap preview) {
            if (i != mPos) return;
            mShownBmp = preview;
            Item it = cur();
            if (it != null && mResult == null) autoScan(it, preview, i);   // q5q_galqr
        }
    };

    /** M500: editor video (taglio, velocita', rotazione, audio, stabilizzazione, foto dal fotogramma) */
    private Q5qVideoEdit mVideoEdit;

    private void openVideoEditor(Item it) {
        if (mVideoEdit != null) return;
        stopVideo();
        mVideoEdit = new Q5qVideoEdit(this, it.uri, it.data, mInsetTop, mInsetBottom, saved -> {
            if (mVideoEdit == null) return;
            mRoot.removeView(mVideoEdit);
            mVideoEdit = null;
            showSystemBars(true);
            if (saved != null) {
                final long nid = ContentUris.parseId(saved);
                mLibraryLoad.execute(() -> {
                    List<Item> list = query();
                    mMain.post(() -> {
                        if (mDestroyed) return;
                        mAll.clear(); mAll.addAll(list);
                        mAlbum = null; mMediaFilter = 0; updateMediaTabs(); mAlbumButton.setText(albumName());
                        filter();
                        int p = indexOfId(nid);
                        if (p >= 0) { mPos = p; showCurrent(); }
                    });
                });
            }
        });
        mRoot.addView(mVideoEdit, new FrameLayout.LayoutParams(-1, -1));
        mVideoEdit.setAlpha(0f);
        mVideoEdit.animate().alpha(1f).setDuration(180).start();
    }

    private void playVideo(Item it) {
        mVideo.setVisibility(View.VISIBLE);
        MediaController mc = new MediaController(this);
        mc.setAnchorView(mVideo);
        mVideo.setMediaController(mc);
        mVideo.setVideoURI(it.uri);
        mVideo.setOnPreparedListener(mp -> { mp.setVideoScalingMode(android.media.MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT); mVideo.start(); mc.show(2500); });
        mVideo.setOnCompletionListener(mp -> stopVideo());
        mVideo.setOnErrorListener((mp, a, b) -> { Toast.makeText(this, "Video non riproducibile", Toast.LENGTH_SHORT).show(); stopVideo(); return true; });
        showBars(false);
    }

    private void stopVideo() {
        if (mVideo == null || mVideo.getVisibility() != View.VISIBLE) return;
        try { mVideo.stopPlayback(); } catch (Throwable ignored) { }
        mVideo.setVisibility(View.GONE);
    }

    private void showSystemBars(boolean show) {
        android.view.WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        if (show) c.show(WindowInsets.Type.systemBars());
        else {
            c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsets.Type.systemBars());
        }
    }

    private void showBars(boolean show) {
        mBarsHidden = !show;
        for (View v : new View[]{mTopBar, mBottomBar}) {
            v.animate().cancel();
            if (show) { v.setVisibility(View.VISIBLE); v.animate().alpha(1f).setDuration(160).start(); }
            else v.animate().alpha(0f).setDuration(160).withEndAction(() -> { if (mBarsHidden) v.setVisibility(View.GONE); }).start();
        }
        showSystemBars(show);
        updatePhotoGlass();
    }

    private void buildTools(Item it) {
        mTools.removeAllViews();
        mToolScroll.setVisibility(mResult == null ? View.VISIBLE : View.GONE);
        if (mResult == null) mResultBar.setVisibility(View.GONE);
        addViewerAction("✎", "Modifica", v -> { if (it.video) openVideoEditor(it); else edit(it); });
        addViewerAction("✦", it.video ? "Video IA" : "IA", v -> showTools(it));
        if (!it.video) addViewerAction("◐", "Regola", v -> openAdjust());
        addViewerAction("⇪", "Condividi", v -> share(it));
        if (it.id >= 0) addViewerAction("✕", "Elimina", v -> delete(it));
        addViewerAction("⋯", "Altro", v -> showMediaActions(it));
        mToolScroll.scrollTo(0, 0);
    }

    private void addViewerAction(String glyph, String label, View.OnClickListener action) {
        LinearLayout b = iconButton(glyph, label, action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.setMargins(dp(2), 0, dp(2), 0);
        b.setMinimumWidth(dp(64));
        mTools.addView(b, params);
    }

    private void showMediaActions(Item it) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        addAction(labels, actions, "Informazioni", this::toggleInfo);
        if (it.rawTwin >= 0) addAction(labels, actions, "Apri il file RAW (DNG)", () -> openRawTwin(it));
        if (!it.video) addAction(labels, actions, "Imposta come (sfondo, contatto)", () -> setAs(it));
        addAction(labels, actions, "Copia negli appunti", () -> copyToClipboard(it));
        addAction(labels, actions, "Apri con un'altra app", () -> openWith(it));
        if (!it.video && it.id >= 0) addAction(labels, actions, "Gomma magica", () -> gomma(it));
        if (it.id >= 0) addAction(labels, actions, "Elimina", () -> delete(it));
        chooseAction("Altro", labels, actions);
    }

    private void openRawTwin(Item it) {
        for (int i = 0; i < mAll.size(); i++) if (mAll.get(i).id == it.rawTwin) {
            mMediaFilter = 4; updateMediaTabs(); filter();
            int p = indexOfId(it.rawTwin);
            if (p >= 0) { mPos = p; showCurrent(); }
            return;
        }
        Toast.makeText(this, "File RAW non trovato", Toast.LENGTH_SHORT).show();
    }

    private void setAs(Item it) {
        try {
            Intent i = new Intent(Intent.ACTION_ATTACH_DATA);
            i.setDataAndType(it.uri, it.mime != null ? it.mime : "image/*");
            i.putExtra("mimeType", it.mime != null ? it.mime : "image/*");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Imposta come"));
        } catch (Throwable t) { Toast.makeText(this, "Nessuna app disponibile", Toast.LENGTH_SHORT).show(); }
    }

    private void copyToClipboard(Item it) {
        android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newUri(getContentResolver(), it.name != null ? it.name : "foto", it.uri));
        Toast.makeText(this, "Copiata negli appunti", Toast.LENGTH_SHORT).show();
    }

    private void openWith(Item it) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(it.uri, it.mime != null ? it.mime : (it.video ? "video/*" : "image/*"));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Apri con"));
        } catch (Throwable t) { Toast.makeText(this, "Nessuna app disponibile", Toast.LENGTH_SHORT).show(); }
    }

    private void showTools(Item it) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (it.video) {
            addAction(labels, actions, "Riduci rumore nel video", () -> runVideo(it, false));
            if (Q5qNpu.has("person"))
                addAction(labels, actions, "Ritratto video", () -> runVideo(it, true));
        } else {
            addAction(labels, actions, "✨ Migliora automaticamente", () -> runTool("migliora"));
            addAction(labels, actions, "Super-risoluzione (x2, x4, zona)", this::askUpscale);
            addAction(labels, actions, "Nitidezza IA", () -> runTool("nitidezza"));
            if (Q5qNightAI.available()) addAction(labels, actions, "Riduci rumore IA", () -> runTool("rumore"));
            if (Q5qNpu.has("dereflect")) addAction(labels, actions, "Togli riflessi", () -> runTool("riflessi"));
            addAction(labels, actions, "Ritratto (sfondo sfocato)", () -> runTool("ritratto"));
            addAction(labels, actions, "Ritocco viso", () -> runTool("viso"));
            addAction(labels, actions, "Gomma magica", () -> gomma(it));
            addAction(labels, actions, "Ripristina foto vecchia", () -> runTool("ripristina"));
            addAction(labels, actions, "Raddrizza orizzonte", () -> runTool("raddrizza"));
            addAction(labels, actions, "Unisci scatti (gruppo, passanti)", () -> burst(it));
            if (Q5qOcr.available()) {
                addAction(labels, actions, "Copia testo", () -> readText(it));
                if (Q5qTranslate.available()) addAction(labels, actions, "Traduci", () -> translate(it));
            }
        }
        chooseAction(it.video ? "Strumenti video IA" : "Strumenti IA  ·  NPU/GPU/CPU secondo il bisogno", labels, actions);
    }

    private static void addAction(List<String> labels, List<Runnable> actions,
                                  String label, Runnable action) {
        labels.add(label);
        actions.add(action);
    }

    private void chooseAction(String title, List<String> labels, List<Runnable> actions) {
        dlg().setTitle(title)
                .setItems(labels.toArray(new String[0]), (dialog, index) -> actions.get(index).run())
                .setNegativeButton("Chiudi", null).show();
    }

    // ============================================================================================ Regola (dal vivo, GPU)

    private static final String[] ADJ = {"Esposizione", "Luminosità", "Contrasto", "Saturazione", "Vividezza", "Calore", "Tinta", "Bianco e nero"};
    private final int[] mAdj = new int[ADJ.length];
    private final android.widget.SeekBar[] mAdjBars = new android.widget.SeekBar[ADJ.length];
    private final TextView[] mAdjVals = new TextView[ADJ.length];

    private void buildAdjustPanel() {
        mAdjustPanel = new LinearLayout(this);
        mAdjustPanel.setOrientation(LinearLayout.VERTICAL);
        mAdjustPanel.setBackground(glass(GLASS_STRONG, 26));
        mAdjustPanel.setPadding(dp(16), dp(10), dp(16), dp(10));
        mAdjustPanel.setVisibility(View.GONE);
        mAdjustPanel.setClickable(true);
        TextView hint = new TextView(this);
        hint.setText("Regola dal vivo  ·  trascina la tendina per il prima/dopo");
        hint.setTextColor(MUTED); hint.setTextSize(12.5f);
        mAdjustPanel.addView(hint);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < ADJ.length; i++) {
            final int k = i;
            LinearLayout r = new LinearLayout(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            TextView l = new TextView(this);
            l.setText(ADJ[i]); l.setTextColor(TEXT); l.setTextSize(13.5f);
            r.addView(l, new LinearLayout.LayoutParams(dp(104), -2));
            android.widget.SeekBar sb = new android.widget.SeekBar(this);
            sb.setMax(200); sb.setProgress(100);
            sb.setProgressTintList(ColorStateList.valueOf(0xffc9b6ff));
            sb.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
            sb.setProgressBackgroundTintList(ColorStateList.valueOf(0x55ffffff));
            sb.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(android.widget.SeekBar s, int p, boolean user) {
                    mAdj[k] = p - 100;
                    mAdjVals[k].setText(mAdj[k] > 0 ? "+" + mAdj[k] : String.valueOf(mAdj[k]));
                    mPhoto.setFilter(new android.graphics.ColorMatrixColorFilter(adjMatrix()));
                }
                @Override public void onStartTrackingTouch(android.widget.SeekBar s) { }
                @Override public void onStopTrackingTouch(android.widget.SeekBar s) { }
            });
            mAdjBars[i] = sb;
            r.addView(sb, new LinearLayout.LayoutParams(0, dp(40), 1));
            TextView v = new TextView(this);
            v.setText("0"); v.setTextColor(MUTED); v.setTextSize(12.5f); v.setGravity(Gravity.END);
            mAdjVals[i] = v;
            r.addView(v, new LinearLayout.LayoutParams(dp(40), -2));
            list.addView(r);
        }
        sv.addView(list);
        mAdjustPanel.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout btns = new LinearLayout(this);
        btns.setGravity(Gravity.CENTER);
        btns.addView(toolButton("Auto", v -> autoAdjust()));
        btns.addView(toolButton("Azzera", v -> setAdj(new int[ADJ.length])));
        btns.addView(toolButton("Annulla", v -> closeAdjust(false)));
        Button save = toolButton("Salva copia", v -> closeAdjust(true));
        save.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33000000), surface(CHIP_ON, 18), surface(Color.WHITE, 18)));
        save.setTextColor(CHIP_ON_TEXT);
        btns.addView(save);
        HorizontalScrollView bs = new HorizontalScrollView(this);
        bs.setHorizontalScrollBarEnabled(false);
        bs.addView(btns);
        mAdjustPanel.addView(bs);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, dp(330), Gravity.BOTTOM);
        lp.setMargins(dp(10), 0, dp(10), dp(10));
        mViewer.addView(mAdjustPanel, lp);
    }

    private void setAdj(int[] v) {
        for (int i = 0; i < ADJ.length; i++) mAdjBars[i].setProgress(v[i] + 100);
    }

    private void openAdjust() {
        Bitmap pv = mPhoto.currentPreview();
        if (pv == null) { Toast.makeText(this, "Attendi il caricamento della foto", Toast.LENGTH_SHORT).show(); return; }
        setAdj(new int[ADJ.length]);
        mPhoto.setCompare(pv, pv, "Originale", "Regolata");
        mPhoto.setFilter(new android.graphics.ColorMatrixColorFilter(adjMatrix()));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mAdjustPanel.getLayoutParams();
        lp.bottomMargin = dp(10) + mInsetBottom;
        lp.height = Math.min(dp(330), Math.round(mRoot.getHeight() * 0.45f));
        mAdjustPanel.setLayoutParams(lp);
        mAdjustPanel.setVisibility(View.VISIBLE);
        mAdjustPanel.setTranslationY(dp(60)); mAdjustPanel.setAlpha(0f);
        mAdjustPanel.animate().translationY(0).alpha(1f).setDuration(200).start();
        mBottomBar.setVisibility(View.GONE);
        updatePhotoGlass();
    }

    private void closeAdjust(boolean save) {
        final float[] m = adjMatrix().getArray().clone();
        boolean changed = false;
        for (int v : mAdj) if (v != 0) changed = true;
        mAdjustPanel.setVisibility(View.GONE);
        mBottomBar.setVisibility(View.VISIBLE);
        mBottomBar.setAlpha(1f);
        mPhoto.clearCompare();
        updatePhotoGlass();
        if (!save || !changed) return;
        final Item it = cur();
        if (it == null) return;
        setBusy("Applico le regolazioni alla foto intera...");
        mWork.execute(() -> {
            Bitmap out = null;
            try {
                Bitmap src = decode(it.uri, MAX_IN_PX, 0);
                if (src != null) {
                    out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
                    Canvas c = new Canvas(out);
                    Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
                    p.setColorFilter(new android.graphics.ColorMatrixColorFilter(m));
                    c.drawBitmap(src, 0, 0, p);
                    src.recycle();
                }
            } catch (Throwable t) { Log.w(TAG, "regola", t); }
            final Bitmap fo = out;
            mMain.post(() -> {
                setBusy(null);
                if (fo == null) { Toast.makeText(this, "Salvataggio non riuscito", Toast.LENGTH_LONG).show(); return; }
                mResult = fo; mBefore = null; mResultTag = "regolata";
                saveResult();
            });
        });
    }

    /** matrice colore delle regolazioni (stessa sull'anteprima GPU e sulla foto intera salvata) */
    private android.graphics.ColorMatrix adjMatrix() {
        android.graphics.ColorMatrix cm = new android.graphics.ColorMatrix();
        float ev = (float) Math.pow(2, mAdj[0] / 100f * 1.5f);
        cm.setScale(ev, ev, ev, 1f);
        float bright = mAdj[1] / 100f * 60f;
        cm.postConcat(new android.graphics.ColorMatrix(new float[]{1, 0, 0, 0, bright, 0, 1, 0, 0, bright, 0, 0, 1, 0, bright, 0, 0, 0, 1, 0}));
        float ct = 1f + mAdj[2] / 100f * 0.7f, off = 128f * (1f - ct);
        cm.postConcat(new android.graphics.ColorMatrix(new float[]{ct, 0, 0, 0, off, 0, ct, 0, 0, off, 0, 0, ct, 0, off, 0, 0, 0, 1, 0}));
        android.graphics.ColorMatrix sat = new android.graphics.ColorMatrix();
        float s = Math.max(0f, 1f + mAdj[3] / 100f + mAdj[4] / 100f * 0.45f);
        if (mAdj[7] > 0) s *= 1f - mAdj[7] / 100f;
        sat.setSaturation(s);
        cm.postConcat(sat);
        float warm = mAdj[5] / 100f, tint = mAdj[6] / 100f;
        cm.postConcat(new android.graphics.ColorMatrix(new float[]{
                1 + 0.14f * warm, 0, 0, 0, 0,
                0, 1 - 0.12f * tint + 0.02f * warm, 0, 0, 0,
                0, 0, 1 - 0.16f * warm, 0, 0,
                0, 0, 0, 1, 0}));
        return cm;
    }

    /** Auto: livelli e contrasto dall'istogramma dell'anteprima (1% - 99%) */
    private void autoAdjust() {
        Bitmap pv = mPhoto.currentPreview();
        if (pv == null) return;
        int w = pv.getWidth(), h = pv.getHeight();
        int step = Math.max(1, (int) Math.sqrt(w * (double) h / 120000));
        int[] hst = new int[256]; int n = 0; long rs = 0, bs = 0;
        int[] row = new int[w];
        for (int y = 0; y < h; y += step) {
            pv.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x += step) {
                int c = row[x];
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                hst[(r * 77 + g * 150 + b * 29) >> 8]++; n++; rs += r; bs += b;
            }
        }
        int lo = 0, hi = 255, acc = 0;
        for (int v = 0; v < 256; v++) { acc += hst[v]; if (acc >= n * 0.01) { lo = v; break; } }
        acc = 0;
        for (int v = 255; v >= 0; v--) { acc += hst[v]; if (acc >= n * 0.01) { hi = v; break; } }
        acc = 0; int med = 128;
        for (int v = 0; v < 256; v++) { acc += hst[v]; if (acc * 2 >= n) { med = v; break; } }
        int[] a = new int[ADJ.length];
        a[0] = Math.max(-60, Math.min(60, Math.round((float) (Math.log(118.0 / Math.max(8, med)) / Math.log(2) / 1.5 * 100) * 0.7f)));
        a[2] = Math.max(-30, Math.min(45, Math.round((230f / Math.max(40, hi - lo) - 1f) / 0.7f * 100 * 0.6f)));
        a[4] = 18;
        float cast = n > 0 ? (rs - bs) / (float) n : 0;
        a[5] = Math.max(-25, Math.min(25, Math.round(-cast / 2.2f)));
        setAdj(a);
    }

    // ============================================================================================ Informazioni

    private TextView mInfoText;
    private HistogramView mHisto;

    private static final class HistogramView extends View {
        int[][] h;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        HistogramView(Context c) { super(c); }
        @Override protected void onDraw(Canvas c) {
            if (h == null) return;
            int max = 1;
            for (int[] ch : h) for (int k = 2; k < 254; k++) max = Math.max(max, ch[k]);
            int[] col = {0x99ff5c6c, 0x9970e08a, 0x996aa8ff};
            p.setBlendMode(android.graphics.BlendMode.PLUS);
            for (int k = 0; k < 3; k++) {
                android.graphics.Path path = new android.graphics.Path();
                path.moveTo(0, getHeight());
                for (int x = 0; x < 256; x++) path.lineTo(x * getWidth() / 255f, getHeight() - Math.min(1f, h[k][x] / (float) max) * getHeight());
                path.lineTo(getWidth(), getHeight()); path.close();
                p.setColor(col[k]);
                c.drawPath(path, p);
            }
        }
    }

    private void buildInfoPanel() {
        mInfoPanel = new LinearLayout(this);
        mInfoPanel.setOrientation(LinearLayout.VERTICAL);
        mInfoPanel.setBackground(glass(GLASS_STRONG, 26));
        mInfoPanel.setPadding(dp(18), dp(14), dp(18), dp(14));
        mInfoPanel.setVisibility(View.GONE);
        mInfoPanel.setClickable(true);
        mHisto = new HistogramView(this);
        mInfoPanel.addView(mHisto, new LinearLayout.LayoutParams(-1, dp(70)));
        mInfoText = new TextView(this);
        mInfoText.setTextColor(TEXT); mInfoText.setTextSize(14); mInfoText.setTextIsSelectable(true);
        mInfoText.setLineSpacing(dp(2), 1f);
        mInfoText.setPadding(0, dp(10), 0, 0);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(mInfoText);
        mInfoPanel.addView(sv, new LinearLayout.LayoutParams(-1, -2));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        lp.setMargins(dp(10), 0, dp(10), dp(10));
        mViewer.addView(mInfoPanel, lp);
        mInfoPanel.setOnClickListener(v -> mInfoPanel.setVisibility(View.GONE));
    }

    private void toggleInfo() {
        if (mInfoPanel.getVisibility() == View.VISIBLE) { mInfoPanel.setVisibility(View.GONE); return; }
        Item it = cur();
        if (it == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) mInfoPanel.getLayoutParams();
        lp.bottomMargin = dp(10) + mBottomBar.getHeight();
        mInfoPanel.setLayoutParams(lp);
        mInfoPanel.setVisibility(View.VISIBLE);
        mInfoPanel.setTranslationY(dp(40)); mInfoPanel.setAlpha(0f);
        mInfoPanel.animate().translationY(0).alpha(1f).setDuration(180).start();
        fillInfo(it);
    }

    private void fillInfo(Item it) {
        mInfoText.setText("...");
        final Bitmap pv = mPhoto.currentPreview();
        new Thread(() -> {
            StringBuilder b = new StringBuilder();
            if (it.name != null) b.append(it.name).append('\n');
            if (it.date > 0) b.append(new SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.ITALY).format(new Date(it.date))).append('\n');
            if (it.w > 0) b.append(it.w).append(" × ").append(it.h).append("  (").append(String.format(Locale.ITALY, "%.1f", it.w * (double) it.h / 1e6)).append(" MP)\n");
            if (it.size > 0) b.append(String.format(Locale.ITALY, "%.1f MB", it.size / 1048576.0)).append(it.mime != null ? "  ·  " + it.mime : "").append('\n');
            if (it.path != null) b.append(it.path).append('\n');
            if (it.rawTwin >= 0) b.append("Con file RAW (DNG) dello stesso scatto\n");
            if (it.video && it.dur > 0) b.append("Durata ").append(dur(it.dur)).append('\n');
            if (!it.video) {
                try (InputStream in = it.data != null && new File(it.data).canRead() ? new java.io.FileInputStream(it.data) : getContentResolver().openInputStream(it.uri)) {
                    if (in != null) {
                        ExifInterface e = new ExifInterface(in);
                        String model = e.getAttribute(ExifInterface.TAG_MODEL);
                        String fn = e.getAttribute(ExifInterface.TAG_F_NUMBER);
                        String iso = e.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS);
                        double exp = e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0);
                        double fl = e.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0);
                        String fl35 = e.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM);
                        String wb = e.getAttribute(ExifInterface.TAG_WHITE_BALANCE);
                        b.append('\n');
                        if (model != null) b.append(model).append('\n');
                        StringBuilder l = new StringBuilder();
                        if (fn != null) l.append("f/").append(fn).append("   ");
                        if (exp > 0) l.append(exp >= 1 ? String.format(Locale.ITALY, "%.1f s", exp) : "1/" + Math.round(1 / exp) + " s").append("   ");
                        if (iso != null) l.append("ISO ").append(iso).append("   ");
                        if (fl > 0) l.append(String.format(Locale.ITALY, "%.1f mm", fl)).append(fl35 != null ? " (" + fl35 + " mm eq.)" : "");
                        if (l.length() > 0) b.append(l.toString().trim()).append('\n');
                        if ("1".equals(wb)) b.append("Bilanciamento del bianco manuale\n");
                        float[] ll = new float[2];
                        if (e.getLatLong(ll)) b.append(String.format(Locale.ROOT, "Posizione %.5f, %.5f", ll[0], ll[1])).append('\n');
                    }
                } catch (Throwable ignored) { }
            }
            int[][] hist = null;
            if (pv != null && !pv.isRecycled()) {
                hist = new int[3][256];
                int w = pv.getWidth(), h = pv.getHeight();
                int step = Math.max(1, (int) Math.sqrt(w * (double) h / 200000));
                int[] row = new int[w];
                for (int y = 0; y < h; y += step) {
                    pv.getPixels(row, 0, w, 0, y, w, 1);
                    for (int x = 0; x < w; x += step) { int c = row[x]; hist[0][(c >> 16) & 255]++; hist[1][(c >> 8) & 255]++; hist[2][c & 255]++; }
                }
            }
            final int[][] fh = hist;
            mMain.post(() -> {
                if (mDestroyed || cur() != it) return;
                mInfoText.setText(b.toString().trim());
                mHisto.h = fh; mHisto.setVisibility(fh != null ? View.VISIBLE : View.GONE); mHisto.invalidate();
            });
        }, "q5q-gal-info").start();
    }

    // ============================================================================================ azioni semplici

    private void edit(Item it) {
        try {
            Intent g = new Intent(Intent.ACTION_EDIT);
            g.setDataAndType(it.uri, "image/*");
            g.setClass(this, Q5qEditActivity.class);
            g.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(g);
        } catch (Throwable t) { Toast.makeText(this, "Editor non disponibile", Toast.LENGTH_SHORT).show(); }
    }

    private void gomma(Item it) {
        try {
            Intent g = new Intent(Intent.ACTION_EDIT);
            g.setDataAndType(it.uri, "image/jpeg");
            g.setClass(this, Q5qEraseActivity.class);
            g.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(g);
        } catch (Throwable t) { Toast.makeText(this, "Gomma non disponibile", Toast.LENGTH_SHORT).show(); }
    }

    private TextView selBtn(String label, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label); b.setTextColor(Color.WHITE); b.setTextSize(14);
        b.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        b.setPadding(dp(14), dp(9), dp(14), dp(9));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), glass(0x33ffffff, 20), surface(Color.WHITE, 20)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(dp(3), 0, dp(3), 0); b.setLayoutParams(lp);
        b.setOnClickListener(l); return b;
    }

    private void enterSel() {
        mSelMode = true; mSel.clear();
        if (mSelBar != null) {
            mSelBar.setVisibility(View.VISIBLE);
            mSelBar.setTranslationY(dp(40)); mSelBar.setAlpha(0f);
            mSelBar.animate().translationY(0).alpha(1f).setDuration(180).start();
        }
        updateSelCount();
        updateGridInsets();
    }

    private void exitSel() {
        if (!mSelMode) return;
        mSelMode = false; mSel.clear();
        if (mSelBar != null) mSelBar.setVisibility(View.GONE);
        updateGridInsets();
        if (mGridView != null) mGridView.invalidate();
    }

    private void toggleSel(int pos) {
        if (pos < 0 || pos >= mShown.size()) return;
        long id = mShown.get(pos).id;
        if (!mSel.remove(id)) mSel.add(id);
        updateSelCount(); mGridView.invalidate();
    }

    /** Seleziona tutti / Deseleziona tutti (tutto quello che e' mostrato: album, filtro o ricerca correnti) */
    private void toggleSelectAll() {
        boolean all = !mShown.isEmpty();
        for (Item it : mShown) if (!mSel.contains(it.id)) { all = false; break; }
        if (all) mSel.clear(); else for (Item it : mShown) mSel.add(it.id);
        updateSelCount();
        mGridView.invalidate();
    }

    private void updateSelCount() {
        if (mSelCount != null) mSelCount.setText(mSel.isEmpty() ? "Seleziona" : mSel.size() + (mSel.size() == 1 ? " selezionato" : " selezionati"));
        if (mSelAll != null) {
            boolean all = !mShown.isEmpty() && mSel.size() >= mShown.size();
            mSelAll.setText(all ? "Deseleziona" : "Seleziona tutti");
        }
    }

    private void favSelected() {
        List<Item> sel = selectedItems(); if (sel.isEmpty()) return;
        boolean allFav = true;
        for (Item it : sel) if (!mFav.contains(it.id)) { allFav = false; break; }
        for (Item it : sel) { if (allFav) mFav.remove(it.id); else mFav.add(it.id); }
        saveFav();
        Toast.makeText(this, allFav ? "Tolti dai preferiti" : sel.size() + " aggiunti ai preferiti", Toast.LENGTH_SHORT).show();
        exitSel();
    }

    private List<Item> selectedItems() {
        List<Item> l = new ArrayList<>();
        for (Item it : mShown) if (mSel.contains(it.id)) l.add(it);
        return l;
    }

    private void shareSelected() {
        List<Item> sel = selectedItems(); if (sel.isEmpty()) return;
        ArrayList<Uri> uris = new ArrayList<>(); boolean anyVideo = false, anyImage = false;
        for (Item it : sel) { uris.add(it.uri); if (it.video) anyVideo = true; else anyImage = true; }
        Intent s2 = new Intent(Intent.ACTION_SEND_MULTIPLE);
        s2.setType(anyVideo && anyImage ? "*/*" : anyVideo ? "video/*" : "image/*");
        s2.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        s2.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(s2, "Condividi " + uris.size()));
    }

    private void deleteSelected() {
        List<Item> sel = selectedItems(); if (sel.isEmpty()) return;
        try {
            ArrayList<Uri> uris = new ArrayList<>();
            for (Item it : sel) uris.add(it.uri);
            mPendingDelete = uris;
            PendingIntent pi = MediaStore.createDeleteRequest(getContentResolver(), uris);
            startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
        } catch (Throwable t) { Toast.makeText(this, "Eliminazione non riuscita", Toast.LENGTH_SHORT).show(); }
    }

    private void enhanceSelected() {
        List<Item> sel = selectedItems(); if (sel.isEmpty()) return;
        ArrayList<Uri> uris = new ArrayList<>();
        for (Item it : sel) if (!it.video) uris.add(it.uri);
        if (uris.isEmpty()) { Toast.makeText(this, "Nessuna foto da migliorare", Toast.LENGTH_SHORT).show(); return; }
        try {
            Intent g = new Intent(Intent.ACTION_SEND_MULTIPLE);
            g.setType("image/*");
            g.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            g.setClassName("org.q5q.npu", "org.q5q.npu.EnhanceActivity");
            g.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(g); exitSel();
        } catch (Throwable t) { Toast.makeText(this, "Motore NPU non disponibile", Toast.LENGTH_SHORT).show(); }
    }

    private void share(Item it) {
        Intent s = new Intent(Intent.ACTION_SEND);
        s.setType(it.video ? "video/*" : "image/*");
        s.putExtra(Intent.EXTRA_STREAM, it.uri);
        s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(s, "Condividi"));
    }

    private void delete(Item it) {
        try {
            List<Uri> l = new ArrayList<>(); l.add(it.uri);
            PendingIntent pi = MediaStore.createDeleteRequest(getContentResolver(), l);
            startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
        } catch (Throwable t) { Toast.makeText(this, "Eliminazione non riuscita", Toast.LENGTH_SHORT).show(); }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_DELETE && res == RESULT_OK) {
            if (mPendingDelete != null) {
                java.util.HashSet<Uri> goneSet = new java.util.HashSet<>(mPendingDelete);
                mPendingDelete = null;
                java.util.Iterator<Item> itr = mAll.iterator();
                while (itr.hasNext()) { Item x = itr.next(); if (goneSet.contains(x.uri)) { mCache.remove(thumbnailKey(x, mThumbEdge)); itr.remove(); } }
                mShown.removeIf(x -> goneSet.contains(x.uri));
                exitSel();
                mGridView.dataChanged();
                Toast.makeText(this, goneSet.size() + " elementi eliminati", Toast.LENGTH_SHORT).show();
                return;
            }
            Item gone = cur();
            if (gone != null) { mAll.remove(gone); mShown.remove(gone); mCache.remove(thumbnailKey(gone, mThumbEdge)); }
            mGridView.dataChanged();
            if (mShown.isEmpty()) { closeViewer(); return; }
            mPos = Math.min(mPos, mShown.size() - 1);
            showCurrent();
        }
    }

    private void info(Item it) {
        new Thread(() -> {
            StringBuilder b = new StringBuilder();
            if (it.name != null) b.append(it.name).append('\n');
            if (it.date > 0) b.append(new SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.ITALY).format(new Date(it.date))).append('\n');
            if (it.w > 0) b.append(it.w).append(" x ").append(it.h).append("  (").append(String.format(Locale.ITALY, "%.1f", it.w * (double) it.h / 1e6)).append(" MP)\n");
            if (it.size > 0) b.append(String.format(Locale.ITALY, "%.1f MB", it.size / 1048576.0)).append('\n');
            if (it.path != null) b.append(it.path).append('\n');
            if (it.video && it.dur > 0) b.append("Durata ").append(dur(it.dur)).append('\n');
            if (!it.video) {
                try (InputStream in = getContentResolver().openInputStream(it.uri)) {
                    if (in != null) {
                        ExifInterface e = new ExifInterface(in);
                        String model = e.getAttribute(ExifInterface.TAG_MODEL);
                        String fn = e.getAttribute(ExifInterface.TAG_F_NUMBER);
                        String iso = e.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS);
                        double exp = e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0);
                        double fl = e.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0);
                        b.append('\n');
                        if (model != null) b.append(model).append('\n');
                        StringBuilder l = new StringBuilder();
                        if (fn != null) l.append("f/").append(fn).append("   ");
                        if (exp > 0) l.append(exp >= 1 ? String.format(Locale.ITALY, "%.1f s", exp) : "1/" + Math.round(1 / exp) + " s").append("   ");
                        if (iso != null) l.append("ISO ").append(iso).append("   ");
                        if (fl > 0) l.append(String.format(Locale.ITALY, "%.1f mm", fl));
                        if (l.length() > 0) b.append(l.toString().trim()).append('\n');
                        float[] ll = new float[2];
                        if (e.getLatLong(ll)) b.append(String.format(Locale.ROOT, "%.5f, %.5f", ll[0], ll[1])).append('\n');
                    }
                } catch (Throwable ignored) { }
            }
            mMain.post(() -> { if (!mDestroyed) dlg().setTitle("Info").setMessage(b.toString().trim()).setPositiveButton("OK", null).show(); });
        }, "q5q-gal-info").start();
    }

    // ============================================================================================ strumenti IA

    /** q5q_trad: testo della foto tradotto in italiano (menu', cartelli, documenti all'estero) */
    private void translate(Item it) {
        setBusy("Lettura e traduzione...\nla prima volta per ogni lingua scarica il suo modello (~30 MB)");
        mWork.execute(() -> {
            String orig = null, tr = null, err = null;
            String[] lang = new String[1];
            try {
                Bitmap bm = decode(it.uri, 12_000_000L, 4000);
                if (bm != null) {
                    int w = bm.getWidth(), h = bm.getHeight();
                    int[] px = new int[w * h];
                    bm.getPixels(px, 0, w, 0, 0, w, h);
                    bm.recycle();
                    orig = Q5qOcr.read(px, w, h);
                }
                if (orig != null && !orig.isEmpty()) tr = Q5qTranslate.toItalian(this, orig, lang);
            } catch (Throwable e) {
                Log.w(TAG, "traduzione", e);
                Throwable c = e.getCause() != null ? e.getCause() : e;
                err = c.getMessage() != null && c.getMessage().contains("non supportata") ? c.getMessage()
                        : "Traduzione non riuscita (serve internet la prima volta per scaricare la lingua)";
            }
            final String fo = orig, ft = tr, fe = err, fl = lang[0];
            mMain.post(() -> {
                setBusy(null);
                if (mDestroyed) return;
                if (fe != null) { Toast.makeText(this, fe, Toast.LENGTH_LONG).show(); return; }
                if (fo == null || fo.isEmpty()) { Toast.makeText(this, "Nessun testo trovato", Toast.LENGTH_LONG).show(); return; }
                TextView tv = new TextView(this);
                tv.setText(ft);
                tv.setTextIsSelectable(true);
                tv.setTextSize(16);
                tv.setPadding(dp(20), dp(12), dp(20), dp(12));
                android.widget.ScrollView sv = new android.widget.ScrollView(this);
                sv.addView(tv);
                String title = "Traduzione" + (fl != null ? " (" + new Locale(fl).getDisplayLanguage(Locale.ITALIAN) + " \u2192 italiano)" : "");
                dlg().setTitle(title).setView(sv)
                        .setPositiveButton("Copia", (d, w) -> {
                            android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
                            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("traduzione", ft));
                            Toast.makeText(this, "Traduzione copiata", Toast.LENGTH_SHORT).show();
                        })
                        .setNeutralButton("Originale", (d, w) -> dlg().setTitle("Testo originale")
                                .setMessage(fo).setPositiveButton("OK", null).show())
                        .setNegativeButton("Chiudi", null).show();
            });
        });
    }

    /** q5q_ocr: testo della foto, da copiare o condividere */
    private void readText(Item it) {
        setBusy("Lettura del testo...");
        mWork.execute(() -> {
            String txt = null;
            try {
                Bitmap bm = decode(it.uri, 12_000_000L, 4000);
                if (bm != null) {
                    int w = bm.getWidth(), h = bm.getHeight();
                    int[] px = new int[w * h];
                    bm.getPixels(px, 0, w, 0, 0, w, h);
                    bm.recycle();
                    txt = Q5qOcr.read(px, w, h);
                }
            } catch (Throwable e) { Log.w(TAG, "ocr", e); }
            final String t = txt;
            if (t != null && it.id >= 0) saveOcr(it.id, t);
            mMain.post(() -> {
                setBusy(null);
                if (mDestroyed) return;
                if (t == null) { Toast.makeText(this, "Lettura del testo non disponibile", Toast.LENGTH_LONG).show(); return; }
                if (t.isEmpty()) { Toast.makeText(this, "Nessun testo trovato", Toast.LENGTH_LONG).show(); return; }
                TextView tv = new TextView(this);
                tv.setText(t);
                tv.setTextIsSelectable(true);
                tv.setTextSize(16);
                tv.setPadding(dp(20), dp(12), dp(20), dp(12));
                android.widget.ScrollView sv = new android.widget.ScrollView(this);
                sv.addView(tv);
                dlg().setTitle("Testo nella foto").setView(sv)
                        .setPositiveButton("Copia", (d, w) -> {
                            android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
                            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("testo", t));
                            Toast.makeText(this, "Testo copiato", Toast.LENGTH_SHORT).show();
                        })
                        .setNeutralButton("Condividi", (d, w) -> {
                            Intent s = new Intent(Intent.ACTION_SEND);
                            s.setType("text/plain");
                            s.putExtra(Intent.EXTRA_TEXT, t);
                            startActivity(Intent.createChooser(s, "Condividi testo"));
                        })
                        .setNegativeButton("Chiudi", null).show();
            });
        });
    }

    // q5q_idlegate (10/11): mentre uno strumento lanciato dall'utente lavora (Migliora, Upscaling...), l'indicizzazione in
    // sottofondo (OCR, ricerca per frasi) si mette in pausa: prima le due cose caricavano reti insieme, la NPU era contesa
    // e la memoria poteva esaurirsi (visto il 10/11: sei app chiuse dal sistema durante un "Migliora").
    private volatile boolean mUserBusy;
    private void q5qWaitIdle() {
        try { while (mUserBusy && !mDestroyed) Thread.sleep(250); } catch (InterruptedException ignored) { }
    }
    private void setBusy(String text) {
        mUserBusy = text != null;
        if (text == null) { mBusy.setVisibility(View.GONE); return; }
        mBusyText.setText(text);
        mBusy.setVisibility(View.VISIBLE);
    }

    private void askUpscale() {
        final Item it = cur();
        if (it == null) return;
        final RectF vis = mPhoto.visibleFraction();
        final boolean zoomed = vis != null && (vis.width() < 0.9f || vis.height() < 0.9f);
        List<String> opts = new ArrayList<>();
        opts.add("Foto intera x2");
        opts.add("Foto intera x4");
        if (zoomed) opts.add("Solo la zona ingrandita x4");
        dlg()
                .setTitle("Upscaling IA (super-risoluzione sulla NPU)")
                .setItems(opts.toArray(new String[0]), (d, w) -> {
                    if (w == 0) runUpscale(it, 2, null);
                    else if (w == 1) runUpscale(it, 4, null);
                    else runUpscale(it, 4, vis);
                })
                .show();
    }

    private void runUpscale(Item it, int factor, RectF region) {
        setBusy("Upscaling in corso...\nsulla NPU di solito bastano pochi secondi; la prima volta il modello si prepara");
        mWork.execute(() -> {
            String msg = null; Bitmap out = null; Bitmap before = null;
            try {
                Bitmap src = decode(it.uri, MAX_IN_PX, 0);
                if (src == null) throw new IllegalStateException("foto non leggibile");
                if (region != null) {
                    int x0 = Math.max(0, (int) (region.left * src.getWidth())), y0 = Math.max(0, (int) (region.top * src.getHeight()));
                    int x1 = Math.min(src.getWidth(), (int) Math.ceil(region.right * src.getWidth()));
                    int y1 = Math.min(src.getHeight(), (int) Math.ceil(region.bottom * src.getHeight()));
                    Bitmap c = Bitmap.createBitmap(src, x0, y0, Math.max(8, x1 - x0), Math.max(8, y1 - y0));
                    if (c != src) src.recycle();
                    src = c;
                }
                int w = src.getWidth(), h = src.getHeight();
                double f = factor;
                if ((double) w * h * f * f > MAX_OUT_PX) f = Math.sqrt(MAX_OUT_PX / ((double) w * h));
                if (f < 1.25) {
                    final String m = "La foto e' gia' grande (" + Math.round(w * (double) h / 1e6) + " MP).\nIngrandisci col dito la zona che ti interessa e scegli \"Solo la zona ingrandita\".";
                    src.recycle();
                    mMain.post(() -> { setBusy(null); dlg().setMessage(m).setPositiveButton("OK", null).show(); });
                    return;
                }
                int dw = (int) Math.round(w * f), dh = (int) Math.round(h * f);
                int[] px = new int[w * h];
                src.getPixels(px, 0, w, 0, 0, w, h);
                long t0 = System.currentTimeMillis();
                int[] dst = null;
                boolean npu = false;
                try { npu = Q5qNpu.enabled() && Q5qNpu.has("sr") && Q5qNpu.onNpu("sr"); } catch (Throwable ignored) { }
                if (npu) dst = Q5qNpu.superRes(px, w, h, dw, dh);
                px = null;
                if (dst != null) {
                    out = Bitmap.createBitmap(dst, dw, dh, Bitmap.Config.ARGB_8888);
                    dst = null;
                    msg = "Upscaling IA: " + w + "x" + h + " → " + dw + "x" + dh + " in " + (System.currentTimeMillis() - t0) / 100 / 10.0 + " s";
                } else {
                    out = classicUpscale(src, dw, dh);
                    msg = "NPU non disponibile: ingrandimento classico " + dw + "x" + dh;
                }
                before = Bitmap.createScaledBitmap(src, dw, dh, true);   // per il confronto Prima/Dopo
                src.recycle();
                Log.i(TAG, msg);
            } catch (Throwable t) {
                Log.w(TAG, "upscaling", t);
                if (out != null) out.recycle();
                out = null;
                msg = t instanceof OutOfMemoryError ? "Memoria insufficiente: prova x2 o una zona piu' piccola" : "Upscaling non riuscito";
            }
            final Bitmap fo = out, fb = before; final String fm = msg;
            mMain.post(() -> showResult(fo, fb, fm, "upscaling"));
        });
    }

    /** ripiego senza NPU: bicubico (due passi) + nitidezza leggera */
    private static Bitmap classicUpscale(Bitmap src, int dw, int dh) {
        Bitmap mid = Bitmap.createScaledBitmap(src, (src.getWidth() + dw) / 2, (src.getHeight() + dh) / 2, true);
        Bitmap out = Bitmap.createScaledBitmap(mid, dw, dh, true);
        if (mid != src && mid != out) mid.recycle();
        out = out.copy(Bitmap.Config.ARGB_8888, true);
        int w = out.getWidth(), h = out.getHeight();
        int[] row = new int[w * 3];
        int[] o = new int[w];
        for (int y = 1; y < h - 1; y++) {
            out.getPixels(row, 0, w, 0, y - 1, w, 3);
            for (int x = 0; x < w; x++) {
                int c = row[w + x];
                if (x == 0 || x == w - 1) { o[x] = c; continue; }
                int r = 0;
                for (int k = 0; k < 3; k++) {
                    int sh = 16 - 8 * k;
                    int v = (c >> sh) & 255;
                    int n = ((row[x] >> sh) & 255) + ((row[2 * w + x] >> sh) & 255) + ((row[w + x - 1] >> sh) & 255) + ((row[w + x + 1] >> sh) & 255);
                    int s = v + (int) (0.35f * (4 * v - n));
                    r |= Math.max(0, Math.min(255, s)) << sh;
                }
                o[x] = 0xFF000000 | r;
            }
            out.setPixels(o, 0, w, 0, y, w, 1);
        }
        return out;
    }

    private static String toolLabel(String what) {
        switch (what) {
            case "migliora": return "Miglioramento in corso...\nl'IA decide cosa serve: nitidezza, rumore, visi, profondita' e colore\n\nLa prima volta la NPU prepara le reti: puo' servire 1-2 minuti. Poi parte subito.";
            case "nitidezza": return "Nitidezza IA in corso...";
            case "rumore": return "Riduzione del rumore IA...\nNAFNet sulla NPU + ricostruzione del dettaglio (qualche decina di secondi)";
            case "ritratto": return "Ritratto in corso...\nscontorno della persona e profondita' della scena sulla NPU";
            case "viso": return "Ritocco del viso in corso...";
            case "riflessi": return "Tolgo i riflessi del vetro...\nDSRNet sulla NPU";
            case "ripristina": return "Ripristino della foto...\ngraffi e macchie, grana, colori";
            case "raddrizza": return "Cerco l'orizzonte e le linee dritte...";
            default: return "Elaborazione...";
        }
    }

    /** nitidezza della foto (varianza del laplaciano su una miniatura ~1024 px): bassa = foto morbida o mossa */
    private static float sharpness(int[] px, int w, int h) {
        int s = Math.max(1, Math.max(w, h) / 1024);
        int sw = w / s, sh = h / s;
        float[] L = new float[sw * sh];
        for (int y = 0; y < sh; y++) for (int x = 0; x < sw; x++) {
            int c = px[(y * s) * w + x * s];
            L[y * sw + x] = (((c >> 16) & 255) * 0.299f + ((c >> 8) & 255) * 0.587f + (c & 255) * 0.114f) / 255f;
        }
        double sum = 0, sq = 0; int n = 0;
        for (int y = 1; y < sh - 1; y++) for (int x = 1; x < sw - 1; x++) {
            int i = y * sw + x;
            float lap = 4 * L[i] - L[i - 1] - L[i + 1] - L[i - sw] - L[i + sw];
            sum += lap; sq += lap * lap; n++;
        }
        if (n == 0) return 1f;
        double m = sum / n;
        return (float) (sq / n - m * m);
    }

    /** mediana della luminanza (0..1) su un campione */
    private static float medianLum(int[] px) {
        int[] hst = new int[256]; int n = 0;
        for (int i = 0; i < px.length; i += 97) {
            int c = px[i];
            hst[(((c >> 16) & 255) * 77 + ((c >> 8) & 255) * 150 + (c & 255) * 29) >> 8]++; n++;
        }
        int acc = 0;
        for (int v = 0; v < 256; v++) { acc += hst[v]; if (acc * 2 >= n) return v / 255f; }
        return 0.5f;
    }

    /** volto piu' grande nella foto gia' dritta: {x, y tra gli occhi, distanza occhi, 0, 1} o null */
    private static float[] findFace(int[] px, int w, int h) {
        int s = Math.max(1, Math.max(w, h) / 1024);
        int sw = (w / s) & ~1, sh = h / s;
        int[] small = new int[sw * sh];
        for (int y = 0; y < sh; y++) for (int x = 0; x < sw; x++) small[y * sw + x] = px[(y * s) * w + x * s];
        Bitmap b0 = Bitmap.createBitmap(small, sw, sh, Bitmap.Config.ARGB_8888);
        Bitmap b = b0.copy(Bitmap.Config.RGB_565, false);
        b0.recycle();
        android.media.FaceDetector.Face[] faces = new android.media.FaceDetector.Face[4];
        int n = new android.media.FaceDetector(sw, sh, faces.length).findFaces(b, faces);
        b.recycle();
        android.media.FaceDetector.Face best = null;
        for (int i = 0; i < n; i++)
            if (faces[i] != null && faces[i].confidence() >= 0.3f && (best == null || faces[i].eyesDistance() > best.eyesDistance()))
                best = faces[i];
        if (best == null) return null;
        android.graphics.PointF m = new android.graphics.PointF();
        best.getMidPoint(m);
        return new float[]{m.x * s, m.y * s, best.eyesDistance() * s, 0f, 1f};
    }

    private void runTool(String what) {
        final Item it = cur();
        if (it == null) return;
        setBusy(toolLabel(what));
        mWork.execute(() -> {
            String msg; Bitmap out = null, before = null;
            try {
                Bitmap src = decode(it.uri, MAX_IN_PX, 0);
                if (src == null) throw new IllegalStateException("foto non leggibile");
                int w = src.getWidth(), h = src.getHeight();
                int[] px = new int[w * h];
                src.getPixels(px, 0, w, 0, 0, w, h);
                before = src;
                long t0 = System.currentTimeMillis();
                StringBuilder done = new StringBuilder();
                boolean npu = Q5qNpu.enabled();
                float[] face = null;
                if (!what.equals("nitidezza") && !what.equals("riflessi") && !what.equals("ripristina") && !what.equals("raddrizza")) {
                    try { face = findFace(px, w, h); } catch (Throwable e) { Log.w(TAG, "volto", e); }
                }
                switch (what) {
                    case "ritratto": {
                        if (face == null) { msg = "Nessun volto trovato: il ritratto ha bisogno di una persona"; px = null; break; }
                        boolean ok = Q5qPortrait.process(px, w, h, face[0], face[1], face[2], 1f);
                        done.append(ok ? "sfondo sfocato secondo la profondita'" : "soggetto non separabile, foto lasciata com'era");
                        break;
                    }
                    case "viso": {
                        if (face == null) { msg = "Nessun volto trovato"; px = null; break; }
                        Q5qSelfie.process(px, w, h, face[0], face[1], face[2], face[3], face[4]);
                        done.append("viso curato (pelle uniforme, occhi vivi, luce sul viso)");
                        break;
                    }
                    case "rumore": {
                        boolean ok = false;
                        try { ok = npu && Q5qNightAI.available() && Q5qNightAI.process(px, w, h, 1.1f); } catch (Throwable ignored) { }
                        if (!ok) { msg = "Riduzione rumore IA non disponibile (NPU spenta o modello assente)"; px = null; break; }
                        done.append(Q5qNightAI.lastInfo.startsWith("rumore") ? "grana e rumore azzerati, dettaglio ricostruito" : "foto gia' pulita: nessun rumore da togliere");
                        break;
                    }
                    case "riflessi": {
                        String[] inf = {""};
                        boolean ok = false;
                        try { ok = npu && Q5qRestore.dereflect(px, w, h, inf); } catch (Throwable e) { Log.w(TAG, "riflessi", e); }
                        if (!ok) {
                            mNoChange = inf[0].isEmpty() ? "Togli riflessi non disponibile (NPU spenta o modello assente)" : inf[0];
                            msg = mNoChange; px = null; break;
                        }
                        done.append(inf[0]);
                        break;
                    }
                    case "ripristina": {
                        Q5qRestore.oldPhoto(px, w, h, npu, done);
                        break;
                    }
                    case "raddrizza": {
                        String[] inf = {""};
                        float[] sal = null; int sw = 0, sh = 0;
                        try {
                            if (npu && Q5qNpu.has("person")) {
                                int sc = Math.max(1, Math.max(w, h) / 512);
                                sw = w / sc; sh = h / sc;
                                int[] sp = new int[sw * sh];
                                for (int y = 0; y < sh; y++) for (int x = 0; x < sw; x++) sp[y * sw + x] = px[(y * sc) * w + x * sc];
                                sal = Q5qNpu.personMask(sp, sw, sh);
                            }
                        } catch (Throwable e) { Log.w(TAG, "soggetto", e); }
                        Q5qRestore.Result rr = Q5qRestore.straighten(px, w, h, sal, sw, sh, inf);
                        if (rr == null) { mNoChange = inf[0]; msg = mNoChange; px = null; break; }
                        px = rr.px; w = rr.w; h = rr.h;
                        done.append(rr.info);
                        break;
                    }
                    case "nitidezza": {
                        boolean ok = false;
                        try { ok = npu && Q5qNpu.has("deblur") && Q5qNpu.restore(px, w, h, "deblur"); } catch (Throwable ignored) { }
                        if (ok) done.append("nitidezza IA (NAFNet sulla NPU)");
                        else { sharpen(px, w, h, 0.6f); done.append("nitidezza classica (NPU non disponibile)"); }
                        break;
                    }
                    default: {   // migliora: l'IA guarda la foto e applica solo quello che serve
                        float sh = sharpness(px, w, h), med = medianLum(px);
                        Log.i(TAG, String.format(Locale.ROOT, "migliora: nitidezza %.5f mediana %.2f volto %s", sh, med, face != null));
                        try {
                            // q5q_nightai: misura il rumore e lo toglie solo se c'e' (foto pulite intatte), con ricostruzione del dettaglio
                            if (npu && Q5qNightAI.available() && Q5qNightAI.process(px, w, h, med < 0.22f ? 1f : 0.7f)
                                    && Q5qNightAI.lastInfo.startsWith("rumore")) done.append("rumore IA, ");
                        } catch (Throwable ignored) { }
                        try {
                            if (npu && sh < SOFT && Q5qNpu.has("deblur") && Q5qNpu.restore(px, w, h, "deblur")) done.append("nitidezza IA, ");
                        } catch (Throwable ignored) { }
                        if (face != null) {
                            try { Q5qSelfie.light(px, w, h, face[0], face[1], face[2], face[3], face[4]); done.append("viso, "); }
                            catch (Throwable e) { Log.w(TAG, "viso", e); }
                        }
                        int lv = Q5qDrama.level;
                        try { Q5qDrama.level = 2; Q5qDrama.process(px, w, h, false); done.append("profondita' e colore, "); }
                        catch (Throwable t) { Log.w(TAG, "look", t); }
                        finally { Q5qDrama.level = lv; }
                        if (done.length() > 2) done.setLength(done.length() - 2);
                        break;
                    }
                }
                if (px == null) {
                    before.recycle(); before = null;
                    msg = mNoChange != null ? mNoChange : msg0(what, face);
                    mNoChange = null;
                }
                else {
                    out = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
                    msg = (done.length() > 0 ? done.toString() : "nessuna modifica") + " in " + (System.currentTimeMillis() - t0) / 100 / 10.0 + " s";
                }
                Log.i(TAG, what + ": " + msg);
            } catch (Throwable t) {
                Log.w(TAG, what, t);
                msg = t instanceof OutOfMemoryError ? "Memoria insufficiente" : "Elaborazione non riuscita";
                if (before != null) { before.recycle(); before = null; }
            }
            final Bitmap fo = out, fb = before; final String fm = msg;
            mMain.post(() -> showResult(fo, fb, fm, what));
        });
    }

    // ============================================================================================ q5q_burst

    /** scatti fatti di fila (stesso album, entro 20 secondi): Foto di gruppo e Togli passanti */
    private List<Item> burstFrames(Item it) {
        List<Item> l = new ArrayList<>();
        for (Item o : mAll) {
            if (o.video || o.id == it.id || it.date <= 0 || o.date <= 0) continue;
            if (!java.util.Objects.equals(o.bucket, it.bucket)) continue;
            if (Math.abs(o.date - it.date) <= 20000) l.add(o);
        }
        l.sort((a, b) -> Long.compare(Math.abs(a.date - it.date), Math.abs(b.date - it.date)));
        while (l.size() > 5) l.remove(l.size() - 1);
        l.add(0, it);
        return l;
    }

    private void burst(Item it) {
        final List<Item> frames = burstFrames(it);
        if (frames.size() < 2) {
            Toast.makeText(this, "Servono altri scatti fatti di fila: scatta 3-5 foto con il telefono fermo, poi riprova da una di quelle", Toast.LENGTH_LONG).show();
            return;
        }
        dlg().setTitle("Unisci " + frames.size() + " scatti")
                .setItems(new String[]{"Foto di gruppo: il viso migliore di ognuno", "Togli passanti e oggetti in movimento"}, (d, w) -> {
                    if (w == 1 && frames.size() < 3) {
                        Toast.makeText(this, "Per togliere i passanti servono almeno 3 scatti di fila", Toast.LENGTH_LONG).show();
                        return;
                    }
                    runBurst(frames, w == 0);
                }).show();
    }

    private void runBurst(List<Item> frames, boolean faces) {
        setBusy(faces ? "Foto di gruppo...\ncerco gli occhi aperti di ognuno negli scatti" : "Tolgo i passanti...\nallineo gli scatti e tengo solo la scena ferma");
        mWork.execute(() -> {
            String msg; Bitmap out = null, before = null;
            try {
                long t0 = System.currentTimeMillis();
                List<Q5qMerge.Frame> fr = new ArrayList<>();
                for (Item f : frames) {
                    Bitmap b = decode(f.uri, 8_000_000L, 0);
                    if (b == null) continue;
                    if (!fr.isEmpty() && (b.getWidth() != fr.get(0).w || b.getHeight() != fr.get(0).h)) { b.recycle(); continue; }
                    Q5qMerge.Frame F = new Q5qMerge.Frame();
                    F.w = b.getWidth(); F.h = b.getHeight();
                    F.px = new int[F.w * F.h];
                    b.getPixels(F.px, 0, F.w, 0, 0, F.w, F.h);
                    if (fr.isEmpty()) before = b; else b.recycle();
                    fr.add(F);
                }
                Q5qMerge.Result r = fr.size() < 2 ? null : faces ? Q5qMerge.bestFaces(fr) : Q5qMerge.removePassersby(fr);
                if (r == null) {
                    msg = faces ? "Nessun viso da migliorare (visi non trovati o occhi gia' aperti in tutti)" : "Scatti troppo diversi tra loro per unirli";
                    if (before != null) { before.recycle(); before = null; }
                } else {
                    out = Bitmap.createBitmap(r.px, r.w, r.h, Bitmap.Config.ARGB_8888);
                    msg = r.info + " in " + (System.currentTimeMillis() - t0) / 100 / 10.0 + " s";
                }
                Log.i(TAG, "unisci scatti: " + msg);
            } catch (Throwable t) {
                Log.w(TAG, "unisci scatti", t);
                msg = t instanceof OutOfMemoryError ? "Memoria insufficiente" : "Unione non riuscita";
                if (before != null) { before.recycle(); before = null; }
            }
            final Bitmap fo = out, fb = before; final String fm = msg;
            mMain.post(() -> showResult(fo, fb, fm, faces ? "gruppo" : "passanti"));
        });
    }

    // ============================================================================================ q5q_videofx

    /** Video notturno pulito / Ritratto video: nuovo video in Film/Q5Q, l'originale resta */
    private void runVideo(Item it, boolean portrait) {
        if (mVideo != null && mVideo.getVisibility() == View.VISIBLE) try { mVideo.pause(); } catch (Throwable ignored) { }
        final String what = portrait ? "Ritratto video" : "Video notturno pulito";
        setBusy(what + "...\npreparazione");
        mWork.execute(() -> {
            Uri dst = null; String msg; String[] info = {""};
            try {
                String name = "Q5Q_" + (portrait ? "ritratto" : "notte") + "_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date());
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name + ".mp4");
                v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/Q5Q");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                dst = getContentResolver().insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                if (dst == null) throw new IllegalStateException("impossibile creare il video");
                boolean ok;
                try (android.os.ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(dst, "rw")) {
                    Q5qVideoFx.Filter f = portrait ? Q5qVideoFx.portrait(1f) : Q5qVideoFx.night(1f);
                    ok = Q5qVideoFx.process(this, it.uri, pfd.getFileDescriptor(), f,
                            p -> mMain.post(() -> setBusy(what + "...\n" + Math.round(p * 100) + "%  (il video originale resta com'e')")), info);
                }
                if (!ok) throw new IllegalStateException(info[0].isEmpty() ? "elaborazione non riuscita" : info[0]);
                ContentValues d = new ContentValues(); d.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(dst, d, null, null);
                msg = what + ": " + info[0] + " · salvato in Film/Q5Q";
            } catch (Throwable t) {
                Log.w(TAG, what, t);
                if (dst != null) try { getContentResolver().delete(dst, null, null); } catch (Throwable ignored) { }
                dst = null;
                msg = what + " non riuscito: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            }
            final String fm = msg; final Uri fd = dst;
            mMain.post(() -> {
                setBusy(null);
                Toast.makeText(this, fm, Toast.LENGTH_LONG).show();
                if (fd != null) reload(false);
            });
        });
    }

    private static String msg0(String what, float[] face) {
        if (what.equals("rumore")) return "Riduzione rumore IA non disponibile (NPU spenta o modello assente)";
        return what.equals("ritratto") ? "Nessun volto trovato: il ritratto ha bisogno di una persona" : "Nessun volto trovato";
    }

    /** sotto questa nitidezza la foto e' "morbida": Migliora usa anche la rete anti-mosso (tarata sui log) */
    private static final float SOFT = 0.0040f;

    /** maschera di contrasto 3x3 sulla luminanza */
    private static void sharpen(int[] px, int w, int h, float k) {
        int[] src = px.clone();
        for (int y = 1; y < h - 1; y++) for (int x = 1; x < w - 1; x++) {
            int i = y * w + x;
            int c = src[i], r = 0;
            for (int s = 0; s < 3; s++) {
                int sh = 16 - 8 * s;
                int v = (c >> sh) & 255;
                int n = ((src[i - 1] >> sh) & 255) + ((src[i + 1] >> sh) & 255) + ((src[i - w] >> sh) & 255) + ((src[i + w] >> sh) & 255);
                r |= Math.max(0, Math.min(255, v + (int) (k * (4 * v - n) / 4f * 2f))) << sh;
            }
            px[i] = 0xFF000000 | r;
        }
    }

    private void showResult(Bitmap out, Bitmap before, String msg, String tag) {
        setBusy(null);
        if (mDestroyed) return;
        if (out == null) {
            if (before != null) before.recycle();
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            return;
        }
        mResult = out; mBefore = before; mResultTag = tag;
        mPhoto.setCompare(before != null ? before : mPhoto.currentPreview(), out, "Prima", "Dopo");
        mToolScroll.setVisibility(View.GONE);
        mAutoScroll.setVisibility(View.GONE);
        mResultBar.removeAllViews();
        TextView hint = new TextView(this);
        hint.setText("⇆ trascina la tendina");
        hint.setTextColor(MUTED); hint.setTextSize(12.5f); hint.setPadding(dp(8), 0, dp(8), 0);
        mResultBar.addView(hint);
        Button keep = toolButton("Salva copia", v -> saveResult());
        keep.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33000000), surface(CHIP_ON, 18), surface(Color.WHITE, 18)));
        keep.setTextColor(CHIP_ON_TEXT);
        mResultBar.addView(keep);
        mResultBar.addView(toolButton("Scarta", v -> discardResult()));
        mResultBar.setVisibility(View.VISIBLE);
        showBars(true);
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private void discardResult() {
        Bitmap r = mResult, b = mBefore;
        mResult = null; mBefore = null;
        mResultBar.setVisibility(View.GONE);
        mToolScroll.setVisibility(View.VISIBLE);
        mPhoto.clearCompare();
    }

    private void saveResult() {
        final Bitmap bm = mResult;
        if (bm == null) return;
        final Item it = cur();
        setBusy("Salvataggio...");
        mWork.execute(() -> {
            Uri img = null;
            try {
                String name = "Q5Q_" + mResultTag + "_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date());
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name + ".jpg");
                v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Q5Q");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                img = getContentResolver().insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                if (img != null) {
                    boolean ok;
                    try (OutputStream os = getContentResolver().openOutputStream(img)) { ok = os != null && bm.compress(Bitmap.CompressFormat.JPEG, 95, os); }
                    // dati dello scatto originale (data, fotocamera, posizione), orientamento gia' applicato
                    if (ok && it != null && !it.video) copyExif(it.uri, img);
                    ContentValues d = new ContentValues(); d.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    getContentResolver().update(img, d, null, null);
                    if (!ok) { getContentResolver().delete(img, null, null); img = null; }
                }
            } catch (Throwable t) { Log.w(TAG, "salva", t); img = null; }
            final Uri saved = img;
            mMain.post(() -> {
                setBusy(null);
                if (saved == null) { Toast.makeText(this, "Salvataggio non riuscito", Toast.LENGTH_LONG).show(); return; }
                Toast.makeText(this, "Salvata in Immagini/Q5Q", Toast.LENGTH_SHORT).show();
                Bitmap r = mResult;
                mResult = null; mBefore = null;
                mShownBmp = null;
                mPhoto.clearCompare();
                // la copia e' piu' recente: la mostro subito dopo aver ricaricato
                long newId = -1;
                try { newId = ContentUris.parseId(saved); } catch (Throwable ignored) { }
                final long fid = newId;
                new Thread(() -> {
                    List<Item> list = query();
                    mMain.post(() -> {
                        if (mDestroyed) return;
                        mAll.clear(); mAll.addAll(list);
                        filter();
                        int p = indexOfId(fid);
                        if (p < 0) { mAlbum = null; mMediaFilter = 0; updateMediaTabs(); mAlbumButton.setText(albumName()); filter(); p = indexOfId(fid); }
                        if (p >= 0) { mPos = p; showCurrent(); }
                        else { mResultBar.setVisibility(View.GONE); mToolScroll.setVisibility(View.VISIBLE); }
                    });
                }, "q5q-gal-reload").start();
            });
        });
    }

    private void copyExif(Uri from, Uri to) {
        try (InputStream in = getContentResolver().openInputStream(from)) {
            if (in == null) return;
            ExifInterface a = new ExifInterface(in);
            try (android.os.ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(to, "rw")) {
                if (pfd == null) return;
                ExifInterface b = new ExifInterface(pfd.getFileDescriptor());
                String[] tags = {ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME, ExifInterface.TAG_MAKE,
                        ExifInterface.TAG_MODEL, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
                        ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_GPS_LATITUDE,
                        ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
                        ExifInterface.TAG_OFFSET_TIME_ORIGINAL};
                for (String t : tags) { String v = a.getAttribute(t); if (v != null) b.setAttribute(t, v); }
                b.setAttribute(ExifInterface.TAG_SOFTWARE, "q5q Galleria");
                b.saveAttributes();
            }
        } catch (Throwable t) { Log.w(TAG, "exif", t); }
    }

    // ============================================================================================ decodifica

    /** foto raddrizzata (EXIF), al massimo maxPx pixel e maxSide di lato (0 = nessun limite di lato) */
    private Bitmap decode(Uri u, long maxPx, int maxSide) {
        try {
            try {
                final int cap = maxSide > 0 ? maxSide : 4096; final long capPx = maxPx;
                android.graphics.ImageDecoder.Source isrc = android.graphics.ImageDecoder.createSource(getContentResolver(), u);
                Bitmap idb = android.graphics.ImageDecoder.decodeBitmap(isrc, (dec, info, s0) -> {
                    dec.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);
                    dec.setMutableRequired(true);
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    int ss = 1; while ((long)(w/ss)*(h/ss) > capPx || Math.max(w,h)/ss > cap) ss *= 2;
                    if (ss > 1) dec.setTargetSampleSize(ss);
                });
                if (idb != null) return idb;
            } catch (Throwable ignoredId) { }
            byte[] src;
            try (InputStream in = getContentResolver().openInputStream(u)) {
                if (in == null) return null;
                ByteArrayOutputStream b = new ByteArrayOutputStream(4 << 20);
                byte[] buf = new byte[1 << 16]; int n;
                while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                src = b.toByteArray();
            }
            BitmapFactory.Options o = new BitmapFactory.Options(); o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(src, 0, src.length, o);
            if (o.outWidth <= 0) return null;
            int ss = 1;
            while ((long) (o.outWidth / ss) * (o.outHeight / ss) > maxPx
                    || (maxSide > 0 && Math.max(o.outWidth, o.outHeight) / ss > maxSide)) ss *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = ss;
            o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bm = BitmapFactory.decodeByteArray(src, 0, src.length, o2);
            if (bm == null) return null;
            int rot = 0; boolean flip = false; boolean haveMs = false;
            try (android.database.Cursor cMs = getContentResolver().query(u, new String[]{MediaStore.Images.Media.ORIENTATION}, null, null, null)) {
                if (cMs != null && cMs.moveToFirst() && !cMs.isNull(0)) { rot = cMs.getInt(0); haveMs = true; }
            } catch (Throwable ignored) { }
            if (!haveMs) try {
                int ori = new ExifInterface(new ByteArrayInputStream(src)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
                switch (ori) {
                    case ExifInterface.ORIENTATION_ROTATE_90: rot = 90; break;
                    case ExifInterface.ORIENTATION_ROTATE_180: rot = 180; break;
                    case ExifInterface.ORIENTATION_ROTATE_270: rot = 270; break;
                    case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: flip = true; break;
                    case ExifInterface.ORIENTATION_TRANSPOSE: rot = 90; flip = true; break;
                    case ExifInterface.ORIENTATION_TRANSVERSE: rot = 270; flip = true; break;
                    case ExifInterface.ORIENTATION_FLIP_VERTICAL: rot = 180; flip = true; break;
                    default: break;
                }
            } catch (Throwable ignored) { }
            if (rot != 0 || flip) {
                Matrix m = new Matrix();
                if (flip) m.postScale(-1, 1);
                m.postRotate(rot);
                Bitmap r = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
                if (r != bm) bm.recycle();
                bm = r;
            }
            if (bm.getConfig() != Bitmap.Config.ARGB_8888 || !bm.isMutable()) {
                Bitmap c = bm.copy(Bitmap.Config.ARGB_8888, true);
                bm.recycle(); bm = c;
            }
            return bm;
        } catch (Throwable t) { Log.w(TAG, "decode", t); return null; }
    }

    // ============================================================================================ q5q_galqr
    private HorizontalScrollView mAutoScroll;
    private LinearLayout mAuto;
    private volatile int mAutoGen = 0;
    private static final java.util.regex.Pattern Q5Q_LINK = java.util.regex.Pattern.compile(
            "(?i)\\b((?:https?://|www\\.)[^\\s<>\"']+[^\\s<>\"'.,;:!?)\\]]|[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}|\\+?\\d[\\d ./-]{7,}\\d)");

    private void autoClear() {
        if (mScanRequest != null) mScanRequest.cancel(true);
        mAutoGen++;
        if (mAuto != null) mAuto.removeAllViews();
        if (mAutoScroll != null) mAutoScroll.setVisibility(View.GONE);
    }

    private void autoChip(String label, String value) {
        if (mDestroyed || mAuto == null) return;
        for (int i = 0; i < mAuto.getChildCount(); i++) if (value.equals(mAuto.getChildAt(i).getTag())) return;
        Button b = toolButton(label.length() > 38 ? label.substring(0, 37) + "…" : label, v -> autoOpen(value));
        b.setTag(value);
        mAuto.addView(b);
        mAutoScroll.setVisibility(View.VISIBLE);
    }

    /** cosa e' un testo: link, email, telefono, Wi-Fi o testo semplice */
    private static String autoKind(String v) {
        String l = v.trim().toLowerCase(Locale.ROOT);
        if (l.startsWith("http://") || l.startsWith("https://") || l.startsWith("www.")) return "link";
        if (l.startsWith("wifi:")) return "wifi";
        if (l.startsWith("mailto:") || l.matches("[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}")) return "mail";
        if (l.startsWith("tel:") || l.matches("\\+?\\d[\\d ./-]{7,}\\d")) return "tel";
        return "testo";
    }

    private static String autoWifi(String v, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|;|:)" + key + ":((?:\\\\.|[^;])*)").matcher(v);
        return m.find() ? m.group(1).replaceAll("\\\\(.)", "$1") : "";
    }

    private void autoOpen(String value) {
        final String kind = autoKind(value);
        final String t = value.trim();
        AlertDialog.Builder d = dlg();
        String show = t;
        if (kind.equals("wifi")) show = "Rete: " + autoWifi(t, "S") + "\nPassword: " + autoWifi(t, "P");
        TextView tv = new TextView(this);
        tv.setText(show);
        tv.setTextIsSelectable(true);
        tv.setTextSize(16);
        tv.setAutoLinkMask(android.text.util.Linkify.ALL);           // collegamenti cliccabili
        tv.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        tv.setPadding(dp(20), dp(12), dp(20), dp(12));
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        final String copy = kind.equals("wifi") ? autoWifi(t, "P") : t;
        d.setTitle(kind.equals("link") ? "Link" : kind.equals("wifi") ? "Rete Wi-Fi" : kind.equals("mail") ? "Email"
                : kind.equals("tel") ? "Telefono" : "Testo").setView(sv);
        if (!kind.equals("testo") && !kind.equals("wifi")) {
            d.setPositiveButton(kind.equals("tel") ? "Chiama" : kind.equals("mail") ? "Scrivi" : "Apri", (x, w) -> {
                try {
                    String u = t;
                    if (kind.equals("link") && !u.toLowerCase(Locale.ROOT).startsWith("http")) u = "https://" + u;
                    if (kind.equals("mail") && !u.toLowerCase(Locale.ROOT).startsWith("mailto:")) u = "mailto:" + u;
                    if (kind.equals("tel") && !u.toLowerCase(Locale.ROOT).startsWith("tel:")) u = "tel:" + u.replace(" ", "");
                    startActivity(new Intent(kind.equals("tel") ? Intent.ACTION_DIAL : Intent.ACTION_VIEW, Uri.parse(u)));
                } catch (Throwable e) { Toast.makeText(this, "Nessuna app per aprirlo", Toast.LENGTH_SHORT).show(); }
            });
        }
        d.setNeutralButton("Copia", (x, w) -> {
            android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("testo", copy));
            Toast.makeText(this, "Copiato", Toast.LENGTH_SHORT).show();
        });
        d.setNegativeButton("Chiudi", null).show();
    }

    private void autoScan(Item it, Bitmap shown, int want) {
        final int gen = ++mAutoGen;
        if (mAuto != null) mAuto.removeAllViews();
        if (mAutoScroll != null) mAutoScroll.setVisibility(View.GONE);
        if (it.video || shown == null) return;
        final Bitmap bm = shown;
        if (mScanRequest != null) mScanRequest.cancel(true);
        mScanRequest = mScanLoad.submit(() -> {
            if (gen != mAutoGen || mDestroyed) return;
            // 1) QR e codici a barre (ML Kit, sul bitmap gia' in memoria)
            try (com.google.mlkit.vision.barcode.BarcodeScanner sc = com.google.mlkit.vision.barcode.BarcodeScanning.getClient()) {
                java.util.List<com.google.mlkit.vision.barcode.common.Barcode> codes = com.google.android.gms.tasks.Tasks.await(
                        sc.process(com.google.mlkit.vision.common.InputImage.fromBitmap(bm, 0)), 4, java.util.concurrent.TimeUnit.SECONDS);
                for (com.google.mlkit.vision.barcode.common.Barcode c : codes) {
                    final String v = c.getRawValue();
                    if (v == null || v.isEmpty()) continue;
                    final String k = autoKind(v);
                    final String lab = (k.equals("wifi") ? "Wi-Fi: " + autoWifi(v, "S") : "QR: " + v.replace("\n", " "));
                    mMain.post(() -> { if (gen == mAutoGen && !mDestroyed) autoChip(lab, v); });
                }
            } catch (Throwable e) { Log.w(TAG, "auto-qr", e); }
            if (gen != mAutoGen || mDestroyed) return;
            // 2) testo sulla NPU (dopo i QR, con la foto ancora aperta)
            try {
                if (!Q5qOcr.available()) return;
                String txt = null;
                {
                    int w = bm.getWidth(), h = bm.getHeight();
                    float sc = Math.min(1f, 3000f / Math.max(w, h));
                    Bitmap sm = sc < 1f ? Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true) : bm;
                    int sw = sm.getWidth(), sh = sm.getHeight();
                    int[] px = new int[sw * sh];
                    sm.getPixels(px, 0, sw, 0, 0, sw, sh);
                    if (sm != bm) sm.recycle();
                    if (gen != mAutoGen || mDestroyed) return;
                    txt = Q5qOcr.read(px, sw, sh);
                    if (txt != null && it.id >= 0) saveOcr(it.id, txt);
                }
                final String t = txt;
                if (t == null || t.trim().length() < 3) return;
                mMain.post(() -> {
                    if (gen != mAutoGen || mDestroyed) return;
                    java.util.regex.Matcher m = Q5Q_LINK.matcher(t);
                    int n = 0;
                    while (m.find() && n < 5) { autoChip(autoKind(m.group(1)).equals("link") ? "🔗 " + m.group(1)
                            : autoKind(m.group(1)).equals("mail") ? "✉ " + m.group(1) : "☎ " + m.group(1), m.group(1)); n++; }
                    autoChip("Testo nella foto", t);
                });
            } catch (Throwable e) { Log.w(TAG, "auto-ocr", e); }
        });
    }

}
