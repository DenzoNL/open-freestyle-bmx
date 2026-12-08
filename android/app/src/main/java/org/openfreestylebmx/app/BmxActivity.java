package org.openfreestylebmx.app;

import android.app.AlertDialog;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;

import org.libsdl.app.SDLActivity;

/*
 * SDL's activity with our libraries and command line (docs/PORTING.md "X6 step 1 (Android arm64)"). SDL loads
 * libSDL3.so and libmain.so and calls libmain.so's SDL_main (src/native/main.c) on its own thread; that changes
 * into the game folder under the app's external files folder (src/native/android.c).
 *
 * The first start without that folder (docs/RELEASE-PLAN.md D2-A): android.c calls pickGameFolder on SDL's
 * thread, which asks for the player's game folder (the Storage Access Framework's folder picker, no storage
 * permission needed), checks it for Scene.Txt and copies it into the app's files folder once.
 */
public class BmxActivity extends SDLActivity {
    private static final int kPickRequest = 0x4f46; /* "OF": apart from SDL's own request codes */

    private static CountDownLatch sDone;
    private static boolean sResult;
    private static String sTarget;

    private static native void nativeTouchState(float x, float y, int flags);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        addContentView(new TouchControlsView(this),
                new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    @Override
    protected String[] getLibraries() {
        return new String[] {"SDL3", "main"};
    }

    @Override
    protected String[] getArguments() {
        return new String[] {"Scene.Txt"};
    }

    /*
     * Called from SDL's thread (android.c) when <files>/game has no Scene.Txt: blocks until the player has picked
     * a folder with the game and it is copied to `target`, or has given up (false).
     */
    public static boolean pickGameFolder(String target) {
        final BmxActivity activity = (BmxActivity) mSingleton;

        if (activity == null) {
            return false;
        }
        sTarget = target;
        sResult = false;
        sDone = new CountDownLatch(1);
        activity.runOnUiThread(() -> activity.ask(null));
        try {
            sDone.await();
        } catch (InterruptedException e) {
            return false;
        }
        return sResult;
    }

    /* The explanation (with a problem from the last try, if any), then the picker; Cancel ends the app. */
    private void ask(String problem) {
        String text = "Open Freestyle BMX needs the files of the PC game.\n\n"
                + "Copy the installed game folder (the one with Scene.Txt and the Assets folder) to this device, "
                + "then choose it in the next screen. It is copied into the app once (about 250 MB).";
        if (problem != null) {
            text = problem + "\n\n" + text;
        }
        new AlertDialog.Builder(this)
                .setTitle("Choose the game folder")
                .setMessage(text)
                .setCancelable(false)
                .setPositiveButton("Choose folder", (d, w) -> {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    startActivityForResult(intent, kPickRequest);
                })
                .setNegativeButton("Quit", (d, w) -> finishPick(false))
                .show();
    }

    private static void finishPick(boolean ok) {
        sResult = ok;
        if (sDone != null) {
            sDone.countDown();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != kPickRequest) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            ask(null);
            return;
        }
        final Uri tree = data.getData();
        final AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle("Copying the game files")
                .setMessage("Starting...")
                .setCancelable(false)
                .show();
        new Thread(() -> {
            String problem = null;
            try {
                copyGame(tree, progress);
            } catch (Exception e) {
                problem = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            final String failed = problem;
            runOnUiThread(() -> {
                progress.dismiss();
                if (failed == null) {
                    finishPick(true);
                } else {
                    ask(failed);
                }
            });
        }).start();
    }

    /* The picked folder's children: {document id, display name, mime type}. */
    private java.util.List<String[]> children(ContentResolver resolver, Uri tree, String parentId) {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
        String[] columns = {DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor c = resolver.query(uri, columns, null, null, null)) {
            while (c != null && c.moveToNext()) {
                out.add(new String[] {c.getString(0), c.getString(1), c.getString(2)});
            }
        }
        return out;
    }

    private int mCopied;

    private void copyGame(Uri tree, AlertDialog progress) throws Exception {
        ContentResolver resolver = getContentResolver();
        String rootId = DocumentsContract.getTreeDocumentId(tree);
        boolean hasScene = false;

        for (String[] child : children(resolver, tree, rootId)) {
            hasScene |= child[1] != null && child[1].equalsIgnoreCase("Scene.Txt");
        }
        if (!hasScene) {
            throw new Exception("That folder does not contain the game (no Scene.Txt in it).");
        }
        File target = new File(sTarget);
        File part = new File(sTarget + ".part");
        deleteTree(part);
        mCopied = 0;
        copyFolder(resolver, tree, rootId, part, progress);
        deleteTree(target);
        if (!part.renameTo(target)) {
            throw new Exception("Could not finish the copy (rename to " + target + ").");
        }
    }

    private void copyFolder(ContentResolver resolver, Uri tree, String id, File dir, AlertDialog progress)
            throws Exception {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new Exception("Cannot create " + dir);
        }
        for (String[] child : children(resolver, tree, id)) {
            String name = child[1];
            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(child[2])) {
                copyFolder(resolver, tree, child[0], new File(dir, name), progress);
                continue;
            }
            if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".exe")) {
                continue; /* the original program: nothing reads it */
            }
            Uri file = DocumentsContract.buildDocumentUriUsingTree(tree, child[0]);
            try (InputStream in = resolver.openInputStream(file);
                    OutputStream out = new FileOutputStream(new File(dir, name))) {
                byte[] buffer = new byte[1 << 16];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                }
            }
            final int count = ++mCopied;
            final String shown = name;
            runOnUiThread(() -> progress.setMessage(count + " files copied\n" + shown));
        }
    }

    private static void deleteTree(File f) {
        File[] list = f.listFiles();
        if (list != null) {
            for (File c : list) {
                deleteTree(c);
            }
        }
        f.delete();
    }

    /* Transparent, multitouch overlay. The native input layer merges these values with a physical pad. */
    private static final class TouchControlsView extends View {
        private static final int STICK = 1, ACCEL = 2, BRAKE = 3;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int stickId = -1, accelId = -1, brakeId = -1;
        private float stickX, stickY;
        private float normX, normY;

        TouchControlsView(BmxActivity activity) {
            super(activity);
            setLayerType(View.LAYER_TYPE_HARDWARE, null);
            paint.setTextAlign(Paint.Align.CENTER);
            nativeTouchState(0f, 0f, 0);
        }

        private float stickRadius() { return Math.min(getWidth(), getHeight()) * 0.145f; }
        private float stickCenterX() { return getWidth() * 0.18f; }
        private float stickCenterY() { return getHeight() * 0.78f; }
        private float buttonRadius() { return Math.min(getWidth(), getHeight()) * 0.105f; }
        private float buttonX() { return getWidth() * 0.83f; }
        private float accelY() { return getHeight() * 0.64f; }
        private float brakeY() { return getHeight() * 0.86f; }

        private void assign(MotionEvent e, int index) {
            int id = e.getPointerId(index);
            float x = e.getX(index), y = e.getY(index);
            float dx = x - stickCenterX(), dy = y - stickCenterY();
            float r = stickRadius() * 1.55f;
            if (stickId < 0 && dx * dx + dy * dy <= r * r) {
                stickId = id;
                updateStick(x, y);
            } else if (accelId < 0 && Math.abs(x - buttonX()) < buttonRadius() * 1.5f
                    && Math.abs(y - accelY()) < buttonRadius() * 1.35f) {
                accelId = id;
            } else if (brakeId < 0 && Math.abs(x - buttonX()) < buttonRadius() * 1.5f
                    && Math.abs(y - brakeY()) < buttonRadius() * 1.35f) {
                brakeId = id;
            }
        }

        private void updateStick(float x, float y) {
            float r = stickRadius();
            float dx = (x - stickCenterX()) / r, dy = (y - stickCenterY()) / r;
            float length = (float)Math.sqrt(dx * dx + dy * dy);
            if (length > 1f) { dx /= length; dy /= length; }
            normX = dx;
            normY = dy;
            stickX = stickCenterX() + normX * r;
            stickY = stickCenterY() + normY * r;
        }

        private void release(int id) {
            if (stickId == id) { stickId = -1; normX = normY = 0f; }
            if (accelId == id) accelId = -1;
            if (brakeId == id) brakeId = -1;
        }

        private void publish() {
            int flags = (stickId >= 0 ? 1 : 0) | (accelId >= 0 ? 2 : 0) | (brakeId >= 0 ? 4 : 0);
            nativeTouchState(normX, normY, flags);
            invalidate();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            int index = event.getActionIndex();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                assign(event, index);
            } else if (action == MotionEvent.ACTION_MOVE) {
                if (stickId >= 0) {
                    int i = event.findPointerIndex(stickId);
                    if (i >= 0) updateStick(event.getX(i), event.getY(i));
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_CANCEL) {
                    stickId = accelId = brakeId = -1;
                    normX = normY = 0f;
                } else {
                    release(event.getPointerId(index));
                }
            } else {
                return true;
            }
            publish();
            return stickId >= 0 || accelId >= 0 || brakeId >= 0
                    || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float r = stickRadius();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x44333333);
            canvas.drawCircle(stickCenterX(), stickCenterY(), r, paint);
            paint.setColor(0x99ffffff);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(2f, r * 0.045f));
            canvas.drawCircle(stickCenterX(), stickCenterY(), r, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xbbffffff);
            float kx = stickId >= 0 ? stickX : stickCenterX();
            float ky = stickId >= 0 ? stickY : stickCenterY();
            canvas.drawCircle(kx, ky, r * 0.34f, paint);
            drawButton(canvas, accelY(), "ACCELERATE", accelId >= 0);
            drawButton(canvas, brakeY(), "BRAKE", brakeId >= 0);
        }

        private void drawButton(Canvas canvas, float cy, String label, boolean pressed) {
            float r = buttonRadius();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(pressed ? 0xcc55bb77 : 0x77555555);
            canvas.drawCircle(buttonX(), cy, r, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(2f, r * 0.05f));
            paint.setColor(0xccffffff);
            canvas.drawCircle(buttonX(), cy, r, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xffffffff);
            paint.setTextSize(Math.max(11f, r * 0.27f));
            canvas.drawText(label, buttonX(), cy + r * 0.08f, paint);
        }

        @Override
        protected void onDetachedFromWindow() {
            nativeTouchState(0f, 0f, 0);
            super.onDetachedFromWindow();
        }
    }

}
