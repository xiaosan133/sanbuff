package com.sanbuff.vdesk.ui;

import com.sanbuff.vdesk.R;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupMenu;
import android.widget.Toast;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 产物文件页：只读缩略图网格，展示 files/out 下的录制视频与各类产物。 */
public class ArtifactActivity extends Activity {

    private static final Set<String> IMAGE_EXT = new HashSet<String>(Arrays.asList(
            "jpg", "jpeg", "png", "webp", "gif", "bmp"));
    private static final Set<String> VIDEO_EXT = new HashSet<String>(Arrays.asList(
            "mp4", "mov", "mkv", "webm", "3gp", "m4v", "avi"));
    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("MM-dd HH:mm", Locale.US);
    private static final int REQ_STORAGE = 203;
    private File mPendingExport;

    private GridView mGrid;
    private TextView mSub;
    private TextView mEmpty;
    private ArtifactAdapter mAdapter;
    private ExecutorService mExec;

    private final List<File> mFiles = new ArrayList<File>();
    private final Map<String, Bitmap> mThumbs = new HashMap<String, Bitmap>();
    private long mThumbBytes;
    private final Set<String> mPending = Collections.synchronizedSet(new HashSet<String>());
    private final Set<String> mFailed = Collections.synchronizedSet(new HashSet<String>());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_artifacts);
        mGrid = findViewById(R.id.grid);
        mSub = findViewById(R.id.tvSub);
        mEmpty = findViewById(R.id.tvEmpty);
        mExec = Executors.newSingleThreadExecutor();
        mAdapter = new ArtifactAdapter(this);
        mGrid.setAdapter(mAdapter);
        mGrid.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= mFiles.size()) return true;
            showItemMenu(view, mFiles.get(position));
            return true;
        });
    }

    private void showItemMenu(View anchor, final File f) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add("导出到 sdcard");
        menu.getMenu().add("删除");
        menu.setOnMenuItemClickListener(item -> {
            String title = String.valueOf(item.getTitle());
            if ("导出到 sdcard".equals(title)) {
                exportArtifact(f);
            } else if ("删除".equals(title)) {
                confirmDelete(f);
            }
            return true;
        });
        menu.show();
    }

    private boolean ensureStoragePermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_STORAGE) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (mPendingExport != null) {
                File f = mPendingExport;
                mPendingExport = null;
                exportArtifact(f);
            }
        } else {
            Toast.makeText(this, "需要存储权限才能导出到 sdcard", Toast.LENGTH_LONG).show();
        }
    }

    private void exportArtifact(final File f) {
        if (f == null || !f.isFile()) {
            Toast.makeText(this, "源文件不存在", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ensureStoragePermission()) {
            mPendingExport = f;
            return;
        }
        new Thread(() -> {
            String destPath = "";
            String err = null;
            try {
                File dl = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS);
                if (dl == null) dl = new File(Environment.getExternalStorageDirectory(), "Download");
                if (!dl.isDirectory() && !dl.mkdirs()) throw new IllegalStateException("无法创建 Download 目录");
                File dest = uniqueFile(dl, f.getName());
                copyFile(f, dest);
                destPath = dest.getAbsolutePath();
                try {
                    MediaScannerConnection.scanFile(this,
                            new String[]{destPath}, null, null);
                } catch (Throwable ignored) {
                }
            } catch (Throwable t) {
                err = String.valueOf(t.getMessage());
            }
            final String fp = destPath;
            final String fe = err;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (fe != null) {
                    Toast.makeText(ArtifactActivity.this, "导出失败: " + fe, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(ArtifactActivity.this,
                            "已导出到 " + fp, Toast.LENGTH_LONG).show();
                }
            });
        }, "artifact-export").start();
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 1000; i++) {
            File c = new File(dir, base + " (" + i + ")" + ext);
            if (!c.exists()) return c;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    private static void copyFile(File src, File dst) throws Exception {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) { }
            }
            if (out != null) {
                try { out.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private void confirmDelete(final File f) {
        new AlertDialog.Builder(this)
                .setTitle("删除产物")
                .setMessage("删除 " + f.getName() + "？")
                .setPositiveButton("删除", (d, w) -> {
                    boolean ok = f.delete();
                    if (ok) {
                        mFiles.remove(f);
                        mThumbs.remove(f.getAbsolutePath());
                        mAdapter.notifyDataSetChanged();
                        mSub.setText("files/out · 共 " + mFiles.size()
                                + " 个文件 · 按修改时间倒序");
                        mEmpty.setVisibility(mFiles.isEmpty() ? View.VISIBLE : View.GONE);
                        mGrid.setVisibility(mFiles.isEmpty() ? View.GONE : View.VISIBLE);
                        Toast.makeText(this, "已删除 " + f.getName(), Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "删除失败", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        scan();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mExec.shutdownNow();
        mThumbs.clear();
        mThumbBytes = 0;
    }

    private void putThumb(String path, Bitmap b) {
        if (mThumbs.containsKey(path)) return;
        if (mThumbBytes + b.getByteCount() > 16L * 1024 * 1024) {
            mThumbs.clear();
            mThumbBytes = 0;
        }
        mThumbs.put(path, b);
        mThumbBytes += b.getByteCount();
    }

    private void scan() {
        final File dir = new File(getFilesDir(), "out");
        new Thread(() -> {
            final List<File> out = new ArrayList<File>();
            File[] arr = dir.listFiles();
            if (arr != null) {
                Arrays.sort(arr, (a, b) -> {
                    long ma = a.lastModified();
                    long mb = b.lastModified();
                    return ma == mb ? a.getName().compareTo(b.getName())
                            : (ma < mb ? 1 : -1);
                });
                for (File f : arr) {
                    if (f.isFile()) out.add(f);
                }
            }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                mFiles.clear();
                mFiles.addAll(out);
                mAdapter.notifyDataSetChanged();
                mSub.setText("files/out · 共 " + out.size() + " 个文件 · 按修改时间倒序");
                mEmpty.setVisibility(out.isEmpty() ? View.VISIBLE : View.GONE);
                mGrid.setVisibility(out.isEmpty() ? View.GONE : View.VISIBLE);
            });
        }, "artifact-scan").start();
    }

    private void requestThumb(final File f, final ImageView iv, final TextView extView) {
        final String path = f.getAbsolutePath();
        iv.setTag(path);
        if (mFailed.contains(path)) return;
        if (!mPending.add(path)) return;
        mExec.execute(() -> {
            Bitmap b = null;
            try {
                b = decodeThumb(f);
            } catch (Throwable ignored) {
            }
            mPending.remove(path);
            if (b == null) {
                mFailed.add(path);
                return;
            }
            final Bitmap fb = b;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                putThumb(path, fb);
                if (!path.equals(iv.getTag())) return;
                iv.setImageBitmap(fb);
                extView.setVisibility(View.GONE);
            });
        });
    }

    private static Bitmap decodeThumb(File f) {
        String ext = extensionOf(f.getName());
        if (isImage(ext)) return decodeImage(f, 512);
        if (isVideo(ext)) return decodeVideo(f, 512);
        return null;
    }

    private static Bitmap decodeImage(File f, int maxDim) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        int sample = 1;
        while (o.outWidth / sample > maxDim * 2 || o.outHeight / sample > maxDim * 2) {
            sample *= 2;
        }
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath(), d);
        return scaleDown(b, maxDim);
    }

    private static Bitmap decodeVideo(File f, int maxDim) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            Bitmap b = mmr.getFrameAtTime(1000000L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (b == null) b = mmr.getFrameAtTime(0);
            return scaleDown(b, maxDim);
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private static Bitmap scaleDown(Bitmap b, int maxDim) {
        if (b == null) return null;
        int w = b.getWidth();
        int h = b.getHeight();
        int m = Math.max(w, h);
        if (m <= maxDim) return b;
        float s = (float) maxDim / m;
        Bitmap r = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * s)),
                Math.max(1, Math.round(h * s)), true);
        if (r != b) b.recycle();
        return r;
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot >= name.length() - 1) return "";
        return name.substring(dot + 1).toUpperCase(Locale.US);
    }

    private static boolean isImage(String ext) {
        return IMAGE_EXT.contains(ext.toLowerCase(Locale.US));
    }

    private static boolean isVideo(String ext) {
        return VIDEO_EXT.contains(ext.toLowerCase(Locale.US));
    }

    private static String formatSize(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024L * 1024) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1f MB", n / 1048576.0);
        }
        return String.format(Locale.US, "%.2f GB", n / 1073741824.0);
    }

    private static final class Holder {
        ImageView thumb;
        TextView ext;
        TextView name;
        TextView meta;
    }

    private static final class ArtifactAdapter extends BaseAdapter {
        private final ArtifactActivity mA;

        ArtifactAdapter(ArtifactActivity a) {
            mA = a;
        }

        @Override
        public int getCount() {
            return mA.mFiles.size();
        }

        @Override
        public Object getItem(int position) {
            return mA.mFiles.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                convertView = LayoutInflater.from(mA)
                        .inflate(R.layout.item_artifact, parent, false);
                h = new Holder();
                h.thumb = convertView.findViewById(R.id.thumb);
                h.ext = convertView.findViewById(R.id.ext);
                h.name = convertView.findViewById(R.id.name);
                h.meta = convertView.findViewById(R.id.meta);
                convertView.setTag(h);
            } else {
                h = (Holder) convertView.getTag();
            }
            File f = mA.mFiles.get(position);
            String ext = extensionOf(f.getName());
            h.name.setText(f.getName());
            h.meta.setText(formatSize(f.length()) + " · "
                    + TIME.format(new Date(f.lastModified())));
            h.ext.setText(ext.isEmpty() ? "FILE" : ext);
            if (isImage(ext) || isVideo(ext)) {
                String path = f.getAbsolutePath();
                Bitmap bmp = mA.mThumbs.get(path);
                if (bmp != null) {
                    h.thumb.setTag(path);
                    h.thumb.setImageBitmap(bmp);
                    h.ext.setVisibility(View.GONE);
                } else {
                    h.thumb.setImageDrawable(null);
                    h.ext.setVisibility(View.VISIBLE);
                    mA.requestThumb(f, h.thumb, h.ext);
                }
            } else {
                h.thumb.setTag(null);
                h.thumb.setImageDrawable(null);
                h.ext.setVisibility(View.VISIBLE);
            }
            return convertView;
        }
    }
}
