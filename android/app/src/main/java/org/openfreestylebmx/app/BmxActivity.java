package org.openfreestylebmx.app;

import android.app.AlertDialog;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.content.SharedPreferences;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.SeekBar;
import android.widget.CheckBox;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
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

    private static native void nativeTouchState(float x, float y, int flags, int buttons);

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

    /*
     * Customizable multitouch controller. Layout and mappings are stored in SharedPreferences,
     * independently of Android's physical-controller detection.
     */
    private static final class TouchControlsView extends View {
        private static final int STICK = -1, ACCEL = -2, BRAKE = -3, LEFT = -4, RIGHT = -5;
        private static final String[] NAMES = {
            "Left stick", "↑", "↓", "A", "B", "X", "Y",
            "L1", "R1", "L2", "R2", "Back", "Start", "←", "→"
        };
        private static final String[] MAP_NAMES = {
            "Button 1", "Button 2", "Button 3", "Button 4", "Button 5", "Button 6",
            "Button 7", "Button 8", "Button 9", "Button 10", "Button 11", "Button 12",
            "Button 13", "Button 14"
        };
        private static final int[] DEFAULT_MAP = {-1,-1,-1,1,2,0,3,4,5,6,7,8,9,-1,-1};
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final SharedPreferences prefs;
        private final Control[] controls = new Control[NAMES.length];
        private final java.util.HashMap<Integer, Integer> pointers = new java.util.HashMap<>();
        private boolean editMode;
        private int editing = -1;
        private float dragDx, dragDy;
        private float stickX, stickY, normX, normY;
        private float sensitivity = 1.0f, deadZone = 0.08f;
        private int steeringMode; /* 0 = analog, 1 = direction buttons */
        private float opacity = 0.72f;
        private float density;

        private static final class Control {
            final int id;
            String label;
            float x, y, size, alpha=1.0f;
            boolean visible = true;
            int mapping;
            Control(int id, String label, float x, float y, float size, int mapping) {
                this.id=id; this.label=label; this.x=x; this.y=y; this.size=size; this.mapping=mapping;
            }
        }

        TouchControlsView(BmxActivity activity) {
            super(activity);
            prefs = activity.getSharedPreferences("touch-controls", BmxActivity.MODE_PRIVATE);
            density = getResources().getDisplayMetrics().density;
            setLayerType(View.LAYER_TYPE_HARDWARE, null);
            paint.setTextAlign(Paint.Align.CENTER);
            float[][] positions = {
                {0.16f,0.78f,0.145f}, {0.84f,0.70f,0.095f}, {0.84f,0.88f,0.095f},
                {0.83f,0.43f,0.065f}, {0.91f,0.52f,0.065f}, {0.75f,0.52f,0.065f},
                {0.83f,0.61f,0.065f}, {0.16f,0.16f,0.060f}, {0.84f,0.16f,0.060f},
                {0.28f,0.16f,0.060f}, {0.72f,0.16f,0.060f}, {0.43f,0.09f,0.052f},
                {0.57f,0.09f,0.052f}, {0.085f,0.78f,0.075f}, {0.255f,0.78f,0.075f}
            };
            for (int i=0;i<controls.length;i++) {
                controls[i] = new Control(i, NAMES[i], positions[i][0], positions[i][1],
                        positions[i][2], DEFAULT_MAP[i]);
                loadControl(controls[i]);
            }
            opacity = prefs.getFloat("opacity", opacity);
            sensitivity = prefs.getFloat("sensitivity", sensitivity);
            deadZone = prefs.getFloat("deadZone", deadZone);
            steeringMode = prefs.getInt("steeringMode", 0);
            nativeTouchState(0f,0f,0,0);
        }

        private void loadControl(Control c) {
            c.x=prefs.getFloat("x"+c.id,c.x);
            c.y=prefs.getFloat("y"+c.id,c.y);
            c.size=prefs.getFloat("size"+c.id,c.size);
            c.alpha=prefs.getFloat("alpha"+c.id,c.alpha);
            c.visible=prefs.getBoolean("visible"+c.id,c.visible);
            c.mapping=prefs.getInt("map"+c.id,c.mapping);
        }
        private void saveControl(Control c) {
            prefs.edit().putFloat("x"+c.id,c.x).putFloat("y"+c.id,c.y)
                .putFloat("size"+c.id,c.size).putFloat("alpha"+c.id,c.alpha).putBoolean("visible"+c.id,c.visible)
                .putInt("map"+c.id,c.mapping).apply();
        }
        private float px(Control c) { return c.x*getWidth(); }
        private float py(Control c) { return c.y*getHeight(); }
        private float radius(Control c) { return Math.max(18*density, c.size*Math.min(getWidth(),getHeight())); }

        private void publish() {
            int flags=(pointers.containsValue(STICK)?1:0) |
                ((pointers.containsValue(ACCEL) || (pointers.containsValue(STICK) && steeringMode == 0 && normY < -0.28f))?2:0) |
                ((pointers.containsValue(BRAKE) || (pointers.containsValue(STICK) && steeringMode == 0 && normY > 0.28f))?4:0) |
                (pointers.containsValue(LEFT)?8:0) | (pointers.containsValue(RIGHT)?16:0);
            int buttons=0;
            for (Integer id : pointers.values()) {
                if (id>=0 && id<32) buttons |= (1<<id);
            }
            nativeTouchState(normX,normY,flags,buttons);
            invalidate();
        }

        private int hit(float x,float y) {
            int best=-1;
            float bestDistance=Float.MAX_VALUE;
            for (Control c:controls) {
                if (!isControlVisible(c)) continue;
                float dx=x-px(c),dy=y-py(c);
                float r=radius(c)*1.45f;
                float d=dx*dx+dy*dy;
                if (d<=r*r && d<bestDistance) { best=c.id; bestDistance=d; }
            }
            return best;
        }

        private boolean isControlVisible(Control c) {
            if (!c.visible) return false;
            if (c.id == 0) return steeringMode == 0;
            if (c.id == 13 || c.id == 14) return steeringMode == 1;
            return true;
        }

        private void updateStick(float x,float y) {
            Control c=controls[0];
            float r=radius(c);
            float dx=(x-px(c))/r, dy=(y-py(c))/r;
            float len=(float)Math.sqrt(dx*dx+dy*dy);
            if (len>1f) { dx/=len; dy/=len; }
            float rawLen=(float)Math.sqrt(dx*dx+dy*dy);
            if (rawLen<deadZone) { dx=0; dy=0; }
            else {
                float scaled=(rawLen-deadZone)/(1f-deadZone);
                float factor=Math.min(1f,scaled/Math.max(rawLen,0.001f))*sensitivity;
                factor=Math.min(1f,factor);
                dx*=factor; dy*=factor;
            }
            normX=dx; normY=dy;
            stickX=px(c)+dx*r; stickY=py(c)+dy*r;
        }

        private void openSettings() {
            final String[] items={"Toggle layout editing","Configure a control","Steering control mode","Overall opacity",
                "Joystick sensitivity","Joystick dead zone","Save layout profile","Load layout profile","Reset layout"};
            new AlertDialog.Builder(getContext()).setTitle("Touch controls")
                .setItems(items,(dialog,which)->{
                    if(which==0){ editMode=!editMode; editing=-1; invalidate(); }
                    else if(which==1) chooseControl();
                    else if(which==2) chooseSteeringMode();
                    else if(which==3) adjustGlobal("Overlay opacity",opacity,0.15f,1.0f,"opacity");
                    else if(which==4) adjustGlobal("Joystick sensitivity",sensitivity,0.25f,2.0f,"sensitivity");
                    else if(which==5) adjustGlobal("Joystick dead zone",deadZone,0.0f,0.35f,"deadZone");
                    else if(which==6) saveProfile();
                    else if(which==7) loadProfile();
                    else resetLayout();
                }).show();
        }

        private void chooseSteeringMode() {
            final String[] modes={"Analog stick","Direction buttons (← / →)"};
            new AlertDialog.Builder(getContext()).setTitle("Steering control mode").setSingleChoiceItems(modes,steeringMode,(d,which)->{
                steeringMode=which;
                prefs.edit().putInt("steeringMode",steeringMode).apply();
                pointers.clear(); normX=normY=0f; publish(); d.dismiss();
            }).setNegativeButton("Cancel",null).show();
        }

        private void chooseControl() {
            new AlertDialog.Builder(getContext()).setTitle("Choose control")
                .setItems(NAMES,(d,which)->editControl(which)).show();
        }

        private void editControl(int index) {
            Control c=controls[index];
            LinearLayout box=new LinearLayout(getContext());
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding((int)(20*density),(int)(8*density),(int)(20*density),(int)(8*density));
            CheckBox shown=new CheckBox(getContext());
            shown.setText("Show this control"); shown.setChecked(c.visible); box.addView(shown);
            TextView sizeLabel=new TextView(getContext()); sizeLabel.setText("Size"); box.addView(sizeLabel);
            SeekBar size=new SeekBar(getContext()); size.setMax(100);
            size.setProgress(Math.max(0,Math.min(100,(int)(c.size*400)))); box.addView(size);
            TextView alphaLabel=new TextView(getContext()); alphaLabel.setText("Opacity"); box.addView(alphaLabel);
            SeekBar alpha=new SeekBar(getContext()); alpha.setMax(100);
            alpha.setProgress((int)(c.alpha*100)); box.addView(alpha);
            TextView mapLabel=new TextView(getContext()); mapLabel.setText("Game button mapping"); box.addView(mapLabel);
            Spinner mapping=new Spinner(getContext());
            mapping.setAdapter(new ArrayAdapter<>(getContext(),android.R.layout.simple_spinner_dropdown_item,MAP_NAMES));
            mapping.setSelection(Math.max(0,Math.min(13,c.mapping))); box.addView(mapping);
            if(c.id<=2 || c.id>=13) { mapLabel.setVisibility(View.GONE); mapping.setVisibility(View.GONE); }
            new AlertDialog.Builder(getContext()).setTitle(c.label).setView(box)
                .setPositiveButton("Save",(d,w)->{
                    c.visible=shown.isChecked();
                    c.size=Math.max(0.035f,size.getProgress()/400f);
                    c.alpha=alpha.getProgress()/100f;
                    if(c.id>=0)c.mapping=mapping.getSelectedItemPosition();
                    saveControl(c); invalidate();
                }).setNegativeButton("Cancel",null).show();
        }

        private void adjustGlobal(String title,float value,float min,float max,String key) {
            LinearLayout box=new LinearLayout(getContext()); box.setPadding(24,8,24,8);
            SeekBar bar=new SeekBar(getContext()); bar.setMax(1000);
            bar.setProgress((int)((value-min)/(max-min)*1000)); box.addView(bar);
            new AlertDialog.Builder(getContext()).setTitle(title).setView(box)
                .setPositiveButton("Save",(d,w)->{
                    float v=min+(max-min)*bar.getProgress()/1000f;
                    if(key.equals("opacity"))opacity=v;
                    else if(key.equals("sensitivity"))sensitivity=v;
                    else deadZone=v;
                    prefs.edit().putFloat(key,v).apply(); invalidate();
                }).setNegativeButton("Cancel",null).show();
        }

        private void saveProfile() {
            EditText name=new EditText(getContext());
            name.setSingleLine(true);
            name.setHint("Layout name");
            new AlertDialog.Builder(getContext()).setTitle("Save layout profile").setView(name)
                .setPositiveButton("Save",(d,w)->{
                    String label=name.getText().toString().trim();
                    if(label.isEmpty()) return;
                    String prefix="profile."+label+".";
                    SharedPreferences.Editor editor=prefs.edit();
                    editor.putFloat(prefix+"opacity",opacity).putFloat(prefix+"sensitivity",sensitivity)
                        .putFloat(prefix+"deadZone",deadZone).putInt(prefix+"steeringMode",steeringMode);
                    for(Control c:controls) {
                        String p=prefix+"control."+c.id+".";
                        editor.putFloat(p+"x",c.x).putFloat(p+"y",c.y).putFloat(p+"size",c.size)
                            .putFloat(p+"alpha",c.alpha).putBoolean(p+"visible",c.visible)
                            .putInt(p+"map",c.mapping);
                    }
                    java.util.Set<String> names=new java.util.HashSet<>(prefs.getStringSet("profiles",new java.util.HashSet<>()));
                    names.add(label);
                    editor.putStringSet("profiles",names).apply();
                }).setNegativeButton("Cancel",null).show();
        }

        private void loadProfile() {
            java.util.Set<String> names=prefs.getStringSet("profiles",new java.util.HashSet<>());
            if(names.isEmpty()) {
                new AlertDialog.Builder(getContext()).setMessage("No saved layout profiles yet.")
                    .setPositiveButton("OK",null).show();
                return;
            }
            String[] labels=names.toArray(new String[0]);
            java.util.Arrays.sort(labels,String.CASE_INSENSITIVE_ORDER);
            new AlertDialog.Builder(getContext()).setTitle("Load layout profile").setItems(labels,(d,which)->{
                String prefix="profile."+labels[which]+".";
                for(Control c:controls) {
                    String p=prefix+"control."+c.id+".";
                    c.x=prefs.getFloat(p+"x",c.x); c.y=prefs.getFloat(p+"y",c.y);
                    c.size=prefs.getFloat(p+"size",c.size); c.alpha=prefs.getFloat(p+"alpha",c.alpha);
                    c.visible=prefs.getBoolean(p+"visible",c.visible);
                    c.mapping=prefs.getInt(p+"map",c.mapping); saveControl(c);
                }
                opacity=prefs.getFloat(prefix+"opacity",opacity);
                sensitivity=prefs.getFloat(prefix+"sensitivity",sensitivity);
                deadZone=prefs.getFloat(prefix+"deadZone",deadZone);
                steeringMode=prefs.getInt(prefix+"steeringMode",steeringMode);
                prefs.edit().putFloat("opacity",opacity).putFloat("sensitivity",sensitivity)
                    .putFloat("deadZone",deadZone).putInt("steeringMode",steeringMode).apply();
                invalidate();
            }).show();
        }

        private void resetLayout() {
            float[][] defaults = {
                {0.16f,0.78f,0.145f}, {0.84f,0.70f,0.095f}, {0.84f,0.88f,0.095f},
                {0.83f,0.43f,0.065f}, {0.91f,0.52f,0.065f}, {0.75f,0.52f,0.065f},
                {0.83f,0.61f,0.065f}, {0.16f,0.16f,0.060f}, {0.84f,0.16f,0.060f},
                {0.28f,0.16f,0.060f}, {0.72f,0.16f,0.060f}, {0.43f,0.09f,0.052f},
                {0.57f,0.09f,0.052f}, {0.085f,0.78f,0.075f}, {0.255f,0.78f,0.075f}
            };
            for(Control c:controls) {
                c.x=defaults[c.id][0]; c.y=defaults[c.id][1]; c.size=defaults[c.id][2];
                c.visible=true; c.alpha=1.0f; c.mapping=DEFAULT_MAP[c.id]; saveControl(c);
            }
            opacity=0.72f; sensitivity=1f; deadZone=0.08f; steeringMode=0;
            prefs.edit().putFloat("opacity",opacity).putFloat("sensitivity",sensitivity)
                .putFloat("deadZone",deadZone).putInt("steeringMode",steeringMode).apply();
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int action=e.getActionMasked(), index=e.getActionIndex(), pointer=e.getPointerId(index);
            if(action==MotionEvent.ACTION_DOWN || action==MotionEvent.ACTION_POINTER_DOWN) {
                float x=e.getX(index),y=e.getY(index);
                if(x>getWidth()-64*density && y<64*density) { openSettings(); return true; }
                int id=hit(x,y);
                if(id<0)return true;
                if(editMode) {
                    editing=id; dragDx=x-px(controls[id]); dragDy=y-py(controls[id]);
                } else {
                    Control c=controls[id];
                    int value=id==0?STICK:(id==1?ACCEL:(id==2?BRAKE:(id==13?LEFT:(id==14?RIGHT:c.mapping))));
                    pointers.put(pointer,value);
                    if(id==0 && steeringMode==0)updateStick(x,y);
                }
                publish(); return true;
            }
            if(action==MotionEvent.ACTION_MOVE) {
                if(editMode && editing>=0) {
                    Control c=controls[editing];
                    c.x=Math.max(0.04f,Math.min(0.96f,(e.getX()-dragDx)/getWidth()));
                    c.y=Math.max(0.05f,Math.min(0.95f,(e.getY()-dragDy)/getHeight()));
                    saveControl(c); invalidate(); return true;
                }
                Integer stickPointer=null;
                for(java.util.Map.Entry<Integer,Integer> entry:pointers.entrySet())
                    if(entry.getValue()==STICK && steeringMode==0) { stickPointer=entry.getKey(); break; }
                if(stickPointer!=null) {
                    int i=e.findPointerIndex(stickPointer);
                    if(i>=0)updateStick(e.getX(i),e.getY(i));
                }
                publish(); return true;
            }
            if(action==MotionEvent.ACTION_POINTER_UP || action==MotionEvent.ACTION_UP) {
                if(editMode) { editing=-1; }
                else {
                    pointers.remove(pointer);
                    boolean stickHeld=pointers.containsValue(STICK);
                    if(!stickHeld)normX=normY=0f;
                    publish();
                }
                return true;
            }
            if(action==MotionEvent.ACTION_CANCEL) {
                pointers.clear(); editing=-1; normX=normY=0f; publish(); return true;
            }
            return true;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            for(Control c:controls) {
                if(!isControlVisible(c))continue;
                float r=radius(c),x=px(c),y=py(c);
                int active=0;
                for(Integer value:pointers.values()) if(value==(c.id==0?STICK:(c.id==1?ACCEL:(c.id==2?BRAKE:(c.id==13?LEFT:(c.id==14?RIGHT:c.mapping)))))) active=1;
                paint.setStyle(Paint.Style.FILL);
                int a=(int)(opacity*c.alpha*150);
                paint.setColor(active!=0?(((int)(opacity*c.alpha*204))<<24)|0x0055bb77:(a<<24)|0x00555555);
                canvas.drawCircle(x,y,r,paint);
                if(c.id==0) { paint.setColor(0xbbffffff); canvas.drawCircle(x+normX*r*0.62f,y+normY*r*0.62f,r*0.32f,paint); }
                paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(Math.max(2*density,r*0.045f));
                paint.setColor(0xccffffff); canvas.drawCircle(x,y,r,paint);
                paint.setStyle(Paint.Style.FILL); paint.setColor(0xffffffff);
                paint.setTextSize(Math.max(10*density,r*0.25f));
                String label=(c.id==0 && steeringMode==0)?"":c.label.toUpperCase(java.util.Locale.ROOT);
                canvas.drawText(label,x,y+paint.getTextSize()*0.35f,paint);
                if(editMode) { paint.setColor(0xffffcc55); canvas.drawCircle(x+r*0.72f,y-r*0.72f,4*density,paint); }
            }
            paint.setStyle(Paint.Style.FILL); paint.setColor(0xddffffff);
            paint.setTextSize(24*density); canvas.drawText("⚙",getWidth()-30*density,34*density,paint);
        }

        @Override protected void onDetachedFromWindow() {
            nativeTouchState(0f,0f,0,0);
            super.onDetachedFromWindow();
        }
    }
}
