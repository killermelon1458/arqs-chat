package us.voidpoint.arqs.chat.other;

import android.app.Activity;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Random;

/**
 * Another app that shares into ARQS Chat, for device tests. It is part of the test APK, so it has its own
 * user ID and process. Java, because the test APK has no Kotlin library of its own. It ends its process
 * right after sharing, as an app that is closed does.
 */
public class ShareSource extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String app = getIntent().getStringExtra("app");
        ArrayList<Uri> files = new ArrayList<>();
        try {
            if (getIntent().getBooleanExtra("drawings", false)) {
                files.add(text("plan.svg", PLAN));
                files.add(text("harmful.svg", harmful()));
            } else {
                files.add(photo("shared photo.jpg"));
                files.add(random("shared small.bin", 5_000));
                files.add(random("shared large.bin", getIntent().getIntExtra("mib", 6) << 20));
            }
        } catch (Exception failure) {
            throw new RuntimeException(failure);
        }
        Intent share = new Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .setClassName(app, "us.voidpoint.arqs.chat.ShareInto")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, files)
            .putExtra(Intent.EXTRA_TEXT, "Shared from another app")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        share.setClipData(clip(files));
        startActivity(share);
        finish();
        new android.os.Handler(getMainLooper()).postDelayed(() -> System.exit(0), 1_000);
    }

    private static android.content.ClipData clip(ArrayList<Uri> files) {
        android.content.ClipData clip = android.content.ClipData.newRawUri("", files.get(0));
        for (Uri uri : files.subList(1, files.size())) clip.addItem(new android.content.ClipData.Item(uri));
        return clip;
    }

    private Uri address(File file) {
        return new Uri.Builder().scheme("content").authority(getPackageName() + ".files").appendPath(file.getName()).build();
    }

    private Uri photo(String name) throws Exception {
        File file = new File(getCacheDir(), name);
        Bitmap bitmap = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888);
        new Canvas(bitmap).drawColor(Color.rgb(40, 120, 200));
        try (FileOutputStream out = new FileOutputStream(file)) { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out); }
        ExifInterface exif = new ExifInterface(file.getPath());
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "12/1,34/1,0/1");
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N");
        exif.setAttribute(ExifInterface.TAG_MAKE, "TESTCAMERA");
        exif.saveAttributes();
        return address(file);
    }

    private static final String PLAN = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 300 200'>"
        + "<path d='M20 20H280V180H20Z M150 20V90 M150 120V180 M20 110H100' fill='none' stroke='#223' stroke-width='4'/>"
        + "<circle cx='215' cy='100' r='30' fill='orange'/><text x='40' y='70' font-size='14'>Kitchen</text>"
        + "<text x='200' y='104' font-size='3'>Small print</text></svg>";

    /** Ten references to ten references, and so on. */
    private static String harmful() {
        StringBuilder out = new StringBuilder("<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 9 9'><defs><rect id='r0' width='9' height='9'/>");
        for (int level = 1; level < 10; level++) {
            out.append("<g id='r").append(level).append("'>");
            for (int i = 0; i < 10; i++) out.append("<use href='#r").append(level - 1).append("'/>");
            out.append("</g>");
        }
        return out.append("</defs><use href='#r9'/></svg>").toString();
    }

    private Uri text(String name, String content) throws Exception {
        File file = new File(getCacheDir(), name);
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(content.getBytes("UTF-8")); }
        return address(file);
    }

    private Uri random(String name, int size) throws Exception {
        File file = new File(getCacheDir(), name);
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(bytes); }
        return address(file);
    }

    /** Hands out the files above, to holders of a grant only. */
    public static class Files extends ContentProvider {
        private File file(Uri uri) { return new File(getContext().getCacheDir(), uri.getLastPathSegment()); }
        @Override public boolean onCreate() { return true; }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
        }
        @Override public String getType(Uri uri) {
            return uri.getLastPathSegment().endsWith(".jpg") ? "image/jpeg"
                : uri.getLastPathSegment().endsWith(".svg") ? "image/svg+xml" : "application/octet-stream";
        }
        @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) {
            MatrixCursor cursor = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            cursor.addRow(new Object[] {uri.getLastPathSegment(), file(uri).length()});
            return cursor;
        }
        @Override public Uri insert(Uri uri, ContentValues values) { return null; }
        @Override public int delete(Uri uri, String s, String[] a) { return 0; }
        @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
    }
}
