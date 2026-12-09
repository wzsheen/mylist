package com.sheenlee.todolist;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.FileProvider;

import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeWebChromeClient;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ImageFileChooser extends BridgeWebChromeClient {
    private static final int MAX_SIDE = 1600;
    private final Activity activity;
    private final ActivityResultLauncher<Intent> picker;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<File> temporaryFiles = new ArrayList<>();
    private ValueCallback<Uri[]> callback;
    private boolean released;

    public ImageFileChooser(Bridge bridge) {
        super(bridge);
        activity = bridge.getActivity();
        picker = bridge.registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (released || callback == null) return;
            Intent data = result.getData();
            if (result.getResultCode() != Activity.RESULT_OK || data == null) {
                complete(null);
                return;
            }
            List<Uri> selected = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    selected.add(data.getClipData().getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                selected.add(data.getData());
            }
            worker.execute(() -> {
                List<Uri> images = new ArrayList<>();
                int failed = 0;
                for (Uri uri : selected) {
                    try {
                        File file = prepareImage(activity, uri);
                        temporaryFiles.add(file);
                        images.add(FileProvider.getUriForFile(activity, activity.getPackageName() + ".fileprovider", file));
                    } catch (IOException | RuntimeException | OutOfMemoryError e) {
                        failed++;
                    }
                }
                final int failures = failed;
                activity.runOnUiThread(() -> {
                    if (released) return;
                    if (failures > 0) Toast.makeText(activity,
                            failures + " 张图片无法读取，请先下载到本地或重新导出后再试", Toast.LENGTH_LONG).show();
                    complete(images.isEmpty() ? null : images.toArray(new Uri[0]));
                });
            });
        });
        worker.execute(() -> {
            File[] oldFiles = activity.getCacheDir().listFiles((dir, name) -> name.startsWith("picked-image-"));
            long cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L;
            if (oldFiles != null) for (File file : oldFiles) {
                if (file.lastModified() < cutoff) file.delete();
            }
        });
    }

    @Override
    public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> result, FileChooserParams params) {
        String[] types = params.getAcceptTypes();
        if (params.isCaptureEnabled() || types.length != 1 || !"image/*".equals(types[0])) {
            return super.onShowFileChooser(view, result, params);
        }
        if (released || callback != null) {
            result.onReceiveValue(null);
            return true;
        }
        callback = result;
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            picker.launch(intent);
        } catch (ActivityNotFoundException e) {
            complete(null);
            Toast.makeText(activity, "没有可用的图片选择器", Toast.LENGTH_SHORT).show();
        }
        return true;
    }

    private void complete(Uri[] images) {
        ValueCallback<Uri[]> current = callback;
        callback = null;
        if (current != null) current.onReceiveValue(images);
    }

    static File prepareImage(Context context, Uri uri) throws IOException {
        String type = context.getContentResolver().getType(uri);
        String extension = type == null ? null : MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
        if (extension == null) {
            try (Cursor cursor = context.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    String name = cursor.getString(0);
                    int dot = name == null ? -1 : name.lastIndexOf('.');
                    if (dot >= 0) extension = name.substring(dot + 1).toLowerCase(Locale.ROOT);
                }
            }
        }
        if (extension == null || !extension.matches("[a-z0-9]{1,10}")) extension = "jpg";
        File source = File.createTempFile("picked-image-", "." + extension, context.getCacheDir());
        try {
            // 云相册的 URI 可能没有长度或不可 seek，先复制再交给解码器和 WebView。
            try (InputStream in = context.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(source)) {
                if (in == null) throw new IOException("图片文件不可用");
                byte[] buffer = new byte[32768];
                int count;
                while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
            }
            if (source.length() == 0) throw new IOException("图片文件为空");
            Bitmap bitmap;
            try {
                bitmap = decodeImage(source);
            } catch (IOException | IllegalArgumentException e) {
                // SVG 等格式交给 WebView；HEIF 和大图优先由系统按目标尺寸解码。
                return source;
            }
            if (bitmap == null) return source;
            File output = null;
            try {
                output = File.createTempFile("picked-image-", ".jpg", context.getCacheDir());
                Bitmap flattened = Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(), Bitmap.Config.ARGB_8888);
                try {
                    Canvas canvas = new Canvas(flattened);
                    canvas.drawColor(Color.WHITE);
                    canvas.drawBitmap(bitmap, 0, 0, null);
                    try (FileOutputStream stream = new FileOutputStream(output)) {
                        if (!flattened.compress(Bitmap.CompressFormat.JPEG, 90, stream)) throw new IOException("图片编码失败");
                    }
                } finally {
                    flattened.recycle();
                }
                source.delete();
                return output;
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                if (output != null) output.delete();
                throw e;
            } finally {
                bitmap.recycle();
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            source.delete();
            throw e;
        }
    }

    private static Bitmap decodeImage(File file) throws IOException {
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, source) -> {
                int width = info.getSize().getWidth(), height = info.getSize().getHeight();
                double scale = Math.min(1d, (double) MAX_SIDE / Math.max(width, height));
                decoder.setTargetSize(Math.max(1, (int) Math.round(width * scale)), Math.max(1, (int) Math.round(height * scale)));
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB));
            });
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        if (options.outWidth <= 0 || options.outHeight <= 0) return null;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > MAX_SIDE * 2) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), options);
        if (bitmap == null) return null;
        try {
            Matrix matrix = new Matrix();
            ExifInterface exif = new ExifInterface(file.getPath());
            int orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            switch (orientation) {
                case 2: matrix.setScale(-1, 1); break;
                case 3: matrix.setRotate(180); break;
                case 4: matrix.setScale(1, -1); break;
                case 5: matrix.setRotate(90); matrix.postScale(-1, 1); break;
                case 6: matrix.setRotate(90); break;
                case 7: matrix.setRotate(270); matrix.postScale(-1, 1); break;
                case 8: matrix.setRotate(270); break;
            }
            float scale = Math.min(1f, (float) MAX_SIDE / Math.max(bitmap.getWidth(), bitmap.getHeight()));
            matrix.postScale(scale, scale);
            Bitmap resized = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
            if (resized != bitmap) bitmap.recycle();
            return resized;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            bitmap.recycle();
            throw e;
        }
    }

    public void release() {
        released = true;
        complete(null);
        worker.execute(() -> {
            for (File file : temporaryFiles) file.delete();
            temporaryFiles.clear();
        });
        worker.shutdown();
    }
}
