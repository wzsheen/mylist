package com.sheenlee.todolist;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.ExifInterface;
import android.net.Uri;
import androidx.core.content.FileProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class ImageFileChooserTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

    private Uri uri(File file) {
        return FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", file);
    }

    private File asset(String name) throws Exception {
        File file = new File(context.getCacheDir(), "fixture-" + name);
        try (InputStream in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open(name);
             FileOutputStream out = new FileOutputStream(file)) {
            byte[] bytes = new byte[32768];
            int count;
            while ((count = in.read(bytes)) != -1) out.write(bytes, 0, count);
        }
        return file;
    }

    @Test
    public void heicBecomesReadableJpeg() throws Exception {
        File source = asset("photo.heic");
        File result = null;
        try {
            result = ImageFileChooser.prepareImage(context, uri(source));
            assertTrue(result.getName().endsWith(".jpg"));
            Bitmap image = BitmapFactory.decodeFile(result.getPath());
            assertNotNull(image);
            assertEquals(1200, image.getWidth());
            assertEquals(800, image.getHeight());
            assertTrue(Color.red(image.getPixel(50, 50)) > 220);
            image.recycle();
        } finally {
            source.delete();
            if (result != null) result.delete();
        }
    }

    @Test
    public void largePhotoIsSampledBeforeReturningToWebView() throws Exception {
        File source = asset("large.jpg");
        File result = null;
        try {
            result = ImageFileChooser.prepareImage(context, uri(source));
            Bitmap image = BitmapFactory.decodeFile(result.getPath());
            assertNotNull(image);
            assertEquals(1600, image.getWidth());
            assertEquals(1200, image.getHeight());
            image.recycle();
        } finally {
            source.delete();
            if (result != null) result.delete();
        }
    }

    @Test
    public void transparentPngUsesWhiteBackground() throws Exception {
        File source = File.createTempFile("fixture-", ".png", context.getCacheDir());
        File result = null;
        try {
            Bitmap image = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888);
            try (FileOutputStream stream = new FileOutputStream(source)) { image.compress(Bitmap.CompressFormat.PNG, 100, stream); }
            image.recycle();
            result = ImageFileChooser.prepareImage(context, uri(source));
            image = BitmapFactory.decodeFile(result.getPath());
            assertEquals(100, image.getWidth());
            assertTrue(Color.red(image.getPixel(5, 5)) > 250);
            assertTrue(Color.green(image.getPixel(5, 5)) > 250);
            image.recycle();
        } finally {
            source.delete();
            if (result != null) result.delete();
        }
    }

    @Test
    public void jpegOrientationIsApplied() throws Exception {
        File source = File.createTempFile("fixture-", ".jpg", context.getCacheDir());
        File result = null;
        try {
            Bitmap image = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888);
            image.eraseColor(Color.RED);
            try (FileOutputStream stream = new FileOutputStream(source)) { image.compress(Bitmap.CompressFormat.JPEG, 90, stream); }
            image.recycle();
            ExifInterface exif = new ExifInterface(source.getPath());
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, "6");
            exif.saveAttributes();
            result = ImageFileChooser.prepareImage(context, uri(source));
            image = BitmapFactory.decodeFile(result.getPath());
            assertEquals(80, image.getWidth());
            assertEquals(120, image.getHeight());
            image.recycle();
        } finally {
            source.delete();
            if (result != null) result.delete();
        }
    }

    @Test
    public void svgRemainsAvailableForBrowserDecoder() throws Exception {
        File source = File.createTempFile("fixture-", ".svg", context.getCacheDir());
        byte[] svg = "<svg xmlns='http://www.w3.org/2000/svg' width='20' height='10'><rect width='20' height='10' fill='red'/></svg>".getBytes(StandardCharsets.UTF_8);
        File result = null;
        try {
            Files.write(source.toPath(), svg);
            result = ImageFileChooser.prepareImage(context, uri(source));
            assertArrayEquals(svg, Files.readAllBytes(result.toPath()));
        } finally {
            source.delete();
            if (result != null) result.delete();
        }
    }

    @Test
    public void emptyFileFailsWithoutLeavingCacheFile() throws Exception {
        File source = File.createTempFile("fixture-", ".png", context.getCacheDir());
        int before = context.getCacheDir().listFiles((dir, name) -> name.startsWith("picked-image-")).length;
        try {
            ImageFileChooser.prepareImage(context, uri(source));
            fail("An empty file must not be imported");
        } catch (java.io.IOException expected) {
            assertEquals(before, context.getCacheDir().listFiles((dir, name) -> name.startsWith("picked-image-")).length);
        } finally {
            source.delete();
        }
    }
}
