package com.carweb.audit;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Standalone UI acceptance driver. Does not patch production code or use uiautomator CLI. */
public final class UiAudit extends Instrumentation {
    private Bundle args;
    private Activity activity;
    private File out;
    private final JSONArray results = new JSONArray();
    private int failures;
    private int plannedSteps;
    private int completedSteps;
    private boolean aborted;
    private String topError = "";
    private String expectedSha = "";
    private String guestSha = "";
    private String expectedVersion = "";
    private String guestVersion = "";
    private int expectedVersionCode;
    private long guestVersionCode;
    private boolean shaMatch;

    @Override public void onCreate(Bundle arguments) { args = arguments; start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            out = new File(getTargetContext().getExternalFilesDir(null), args.getString("out", "audit"));
            if (!out.exists() && !out.mkdirs()) throw new Exception("Cannot create output");
            getUiAutomation();
            Intent intent = getTargetContext().getPackageManager().getLaunchIntentForPackage("com.carweb.tvb");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            activity = startActivitySync(intent);
            SystemClock.sleep(2500);
            String planPath = args.getString("plan");
            JSONArray plan = new JSONArray(new String(Files.readAllBytes(new File(planPath).toPath()), StandardCharsets.UTF_8));
            plannedSteps = plan.length();
            expectedSha = args.getString("expected_sha256", "").trim().toLowerCase(java.util.Locale.US);
            expectedVersion = args.getString("expected_version_name", "").trim();
            try { expectedVersionCode = Integer.parseInt(args.getString("expected_version_code", "0")); }
            catch (NumberFormatException ignored) { expectedVersionCode = 0; }
            verifyTargetIdentity();
            for (int i=0; i<plan.length(); i++) {
                JSONObject step=plan.getJSONObject(i);
                String name=String.format(java.util.Locale.US,"%02d-%s",i,step.optString("name","step"));
                JSONObject row=new JSONObject(); row.put("name",name); row.put("action",step);
                try {
                    act(step);
                    SystemClock.sleep(step.optInt("settle",450));
                    JSONArray waitTexts=step.optJSONArray("expect");
                    long until=SystemClock.uptimeMillis()+step.optInt("wait",10000);
                    while(waitTexts!=null && SystemClock.uptimeMillis()<until) {
                        JSONArray probe=new JSONArray();walk(getUiAutomation().getRootInActiveWindow(),probe,0);
                        String raw=probe.toString();boolean ready=true;
                        for(int k=0;k<waitTexts.length();k++) if(!raw.contains(waitTexts.getString(k))) ready=false;
                        if(ready)break;SystemClock.sleep(250);
                    }
                    JSONObject state=capture(name);
                    String texts=state.getJSONArray("nodes").toString();
                    JSONArray expected=step.optJSONArray("expect");
                    if(expected!=null) for(int k=0;k<expected.length();k++) {
                        if(!texts.contains(expected.getString(k))) throw new AssertionError("Missing: "+expected.getString(k));
                    }
                    JSONArray absent=step.optJSONArray("absent");
                    if(absent!=null) for(int k=0;k<absent.length();k++) {
                        if(texts.contains(absent.getString(k))) throw new AssertionError("Still present: "+absent.getString(k));
                    }
                    row.put("pass",true);
                } catch(Throwable e) { failures++; row.put("pass",false); row.put("error",e.toString()); }
                results.put(row); completedSteps++; write(new File(out,"result.json"),summary());
                Bundle progress=new Bundle(); progress.putString("step",name); progress.putBoolean("pass",row.optBoolean("pass")); sendStatus(0,progress);
                if(!row.optBoolean("pass") && step.optBoolean("stopOnFailure",true)) { aborted = true; break; }
            }
            result.putInt("failed",failures); result.putString("output",out.getAbsolutePath());
        } catch(Throwable e) { failures++; topError = e.toString(); aborted = true; result.putString("error",topError); }
        try { if(out!=null) write(new File(out,"result.json"),summary()); } catch(Throwable ignored) {}
        result.putInt("failed",failures); finish(failures==0?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
    }
    private JSONObject summary() throws Exception {
        JSONObject o=new JSONObject(); o.put("failed",failures); o.put("steps",results);
        o.put("plannedSteps",plannedSteps); o.put("completedSteps",completedSteps);
        o.put("aborted",aborted); o.put("complete",!aborted && completedSteps == plannedSteps);
        o.put("topError",topError);
        o.put("expectedSha",expectedSha); o.put("guestSha",guestSha); o.put("shaMatch",shaMatch);
        o.put("expectedVersion",expectedVersion); o.put("guestVersion",guestVersion);
        o.put("expectedVersionCode",expectedVersionCode); o.put("guestVersionCode",guestVersionCode);
        o.put("pid",android.os.Process.myPid()); o.put("package",getTargetContext().getPackageName());
        String source=getTargetContext().getApplicationInfo().sourceDir;
        o.put("apkPath",source);
        java.security.MessageDigest md=java.security.MessageDigest.getInstance("SHA-256");
        try(java.io.InputStream in=new java.io.FileInputStream(source)) { byte[] b=new byte[32768]; int n; while((n=in.read(b))!=-1)md.update(b,0,n); }
        StringBuilder sha=new StringBuilder();for(byte b:md.digest())sha.append(String.format("%02x",b));o.put("sha256",sha.toString());
        return o;
    }

    private void verifyTargetIdentity() throws Exception {
        String source = getTargetContext().getApplicationInfo().sourceDir;
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream in = new java.io.FileInputStream(source)) {
            byte[] b = new byte[32768]; int n;
            while ((n = in.read(b)) != -1) md.update(b, 0, n);
        }
        StringBuilder hash = new StringBuilder();
        for (byte b : md.digest()) hash.append(String.format(java.util.Locale.US, "%02x", b));
        guestSha = hash.toString();
        android.content.pm.PackageInfo info = getTargetContext().getPackageManager()
                .getPackageInfo("com.carweb.tvb", 0);
        guestVersion = info.versionName == null ? "" : info.versionName;
        guestVersionCode = android.os.Build.VERSION.SDK_INT >= 28
                ? info.getLongVersionCode() : info.versionCode;
        shaMatch = !expectedSha.isEmpty() && expectedSha.equals(guestSha);
        if (!shaMatch) throw new AssertionError("Installed APK SHA mismatch");
        if (expectedVersion.isEmpty() || !expectedVersion.equals(guestVersion)) {
            throw new AssertionError("Installed versionName mismatch");
        }
        if (expectedVersionCode <= 0 || expectedVersionCode != guestVersionCode) {
            throw new AssertionError("Installed versionCode mismatch");
        }
    }

    private void act(JSONObject s) throws Exception {
        String op=s.optString("op","capture");
        if("capture".equals(op)) return;
        if ("motion".equals(op)) {
            JSONObject r = MotionAudit.run(this, activity, out, s.getString("profile"));
            write(new File(out, "motion.json"), r);
            if (!r.getBoolean("pass")) throw new AssertionError("Motion checks failed; see motion.json");
            return;
        }
        if("icons".equals(op)) { JSONObject r=IconAudit.run(getTargetContext(),out);write(new File(out,"icons.json"),r);if(!r.optBoolean("pass"))throw new AssertionError(r.toString());return; }
        if("update-flow".equals(op)) { JSONObject r=UpdateFlowAudit.run(this,activity,out);write(new File(out,"update-flow.json"),r);if(!r.optBoolean("pass"))throw new AssertionError(r.toString());return; }
        if("backend".equals(op)) {
            JSONObject result=DownloadAudit.run(getTargetContext()); JSONObject update=UpdateAudit.run(getTargetContext());
            JSONArray merged=result.optJSONArray("checks"), extra=update.optJSONArray("checks");
            for(int i=0;i<extra.length();i++) merged.put(extra.getJSONObject(i));
            result.put("updateAudit",update); result.put("pass",result.optBoolean("pass")&&update.optBoolean("pass"));
            write(new File(out,"download-behavior.json"),result);
            if(!result.optBoolean("pass")) throw new AssertionError(result.toString()); return;
        }
        if("downgrade-guard".equals(op)) {
            JSONObject state=runDowngradeGuard(); write(new File(out,"downgrade-guard.json"),state);
            if(!state.optBoolean("pass")) throw new AssertionError(state.toString()); return;
        }
        if("restart-target".equals(op)) {
            JSONObject state=restartTargetAndCheckSaf(); write(new File(out,"saf-restart.json"),state);
            if(!state.optBoolean("pass")) throw new AssertionError(state.toString()); return;
        }
        if("cleanup-fixtures".equals(op)) {
            Class<?> type=Class.forName("com.carweb.tvb.DownloadCenter",true,getTargetContext().getClassLoader());
            Object center=type.getMethod("get",android.content.Context.class).invoke(null,getTargetContext());
            java.util.List<?> records=(java.util.List<?>)type.getMethod("tasks").invoke(center);
            java.util.List<String> selected=new java.util.ArrayList<>();
            long since=s.getLong("since");
            if(since<1794900000000L)throw new IllegalArgumentException("Cleanup cutoff is too broad");
            for(Object record:records) {
                Class<?> rt=record.getClass();
                String url=(String)rt.getField("url").get(record);
                long at=rt.getField("createdAt").getLong(record);
                int dest=rt.getField("dest").getInt(record);
                if(at>=since && dest==1 && url.startsWith("http://10.0.2.2:8099/")) {
                    String id=(String)rt.getField("id").get(record);selected.add(id);
                    type.getMethod("remove",String.class).invoke(center,id);
                }
            }
            long until=SystemClock.uptimeMillis()+8000;int remaining;
            do { remaining=0;for(String id:selected)if(type.getMethod("byId",String.class).invoke(center,id)!=null)remaining++;
                if(remaining>0)SystemClock.sleep(100);
            } while(remaining>0 && SystemClock.uptimeMillis()<until);
            JSONObject report=new JSONObject();report.put("matched",selected.size());report.put("remaining",remaining);
            write(new File(out,"cleanup.json"),report);
            if(remaining!=0)throw new AssertionError("Fixture cleanup incomplete");
            return;
        }
        if("tap".equals(op)) { tap((float)s.getDouble("x"),(float)s.getDouble("y"),s.optInt("hold",70)); return; }
        if("back".equals(op)) { key(KeyEvent.KEYCODE_BACK); return; }
        if("key".equals(op)) { key(s.getInt("key")); return; }
        if("swipe".equals(op)) {
            float x=(float)s.getDouble("x"),y=(float)s.getDouble("y"),x2=(float)s.getDouble("toX"),y2=(float)s.getDouble("toY");
            long t=SystemClock.uptimeMillis(); motion(t,t,MotionEvent.ACTION_DOWN,x,y);
            for(int i=1;i<=20;i++){SystemClock.sleep(s.optInt("duration",400)/20);motion(t,SystemClock.uptimeMillis(),MotionEvent.ACTION_MOVE,x+(x2-x)*i/20,y+(y2-y)*i/20);}
            motion(t,SystemClock.uptimeMillis(),MotionEvent.ACTION_UP,x2,y2);return;
        }
        if("click".equals(op)||"document-click".equals(op)||"text".equals(op)||"longClick".equals(op)) {
            AccessibilityNodeInfo node=null;
            long deadline=SystemClock.uptimeMillis()+s.optInt("timeout",5000);
            while(node==null && SystemClock.uptimeMillis()<deadline) {
                node=find(getUiAutomation().getRootInActiveWindow(),s.getString("target"));
                if(node==null)SystemClock.sleep(200);
            }
            if(node==null) { if(s.optBoolean("optional",false))return;throw new Exception("Control missing: "+s.getString("target")); }
            if("document-click".equals(op)) {
                if(!node.isEnabled())throw new AssertionError("System document control disabled: "+s.getString("target"));
                Rect b=new Rect();node.getBoundsInScreen(b);
                try(android.os.ParcelFileDescriptor.AutoCloseInputStream stream=new android.os.ParcelFileDescriptor.AutoCloseInputStream(getUiAutomation().executeShellCommand("input tap "+b.centerX()+" "+b.centerY()))){byte[] buf=new byte[512];while(stream.read(buf)!=-1){}}return;
            }
            if("text".equals(op)) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                Bundle a=new Bundle();a.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,s.getString("value"));
                if(!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,a))throw new Exception("setText refused");return;
            }
            if("longClick".equals(op)) { Rect b=new Rect();node.getBoundsInScreen(b);tap(b.centerX(),b.centerY(),800);return; }
            AccessibilityNodeInfo cursor=node;
            while(cursor!=null && !cursor.isClickable())cursor=cursor.getParent();
            if(cursor!=null) { if(!cursor.performAction(AccessibilityNodeInfo.ACTION_CLICK))throw new Exception("click refused"); }
            else { Rect b=new Rect();node.getBoundsInScreen(b);tap(b.centerX(),b.centerY(),70); }
            return;
        }
        throw new Exception("Unknown op: "+op);
    }
    private JSONObject runDowngradeGuard() throws Exception {
        java.lang.reflect.Field resultField=activity.getClass().getDeclaredField("updateResult"); resultField.setAccessible(true);
        java.lang.reflect.Field pendingField=activity.getClass().getDeclaredField("pendingDownloadId"); pendingField.setAccessible(true);
        Object original=resultField.get(activity);
        Class<?> resultClass=Class.forName("com.carweb.tvb.UpdateChecker$Result",true,activity.getClassLoader());
        java.lang.reflect.Constructor<?> ctor=resultClass.getDeclaredConstructor(String.class,String.class,String.class,String.class,long.class,int.class,String.class,String.class);
        ctor.setAccessible(true); Object stale=ctor.newInstance("v6.19","6.19","car-browser-6.19.apk","https://dl.736.de5.net/car-browser/car-browser-6.19.apk",727668L,30,"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","test");
        resultField.set(activity,stale); long before=pendingField.getLong(activity); final Throwable[] error=new Throwable[1];
        runOnMainSync(()->{try{java.lang.reflect.Method method=activity.getClass().getDeclaredMethod("startUpdateDownload");method.setAccessible(true);method.invoke(activity);}catch(Throwable t){error[0]=t;}});
        long after=pendingField.getLong(activity); resultField.set(activity,original);
        JSONObject state=new JSONObject();state.put("pendingBefore",before);state.put("pendingAfter",after);state.put("error",error[0]==null?"":error[0].toString());
        state.put("pass",error[0]==null&&before==-1L&&after==-1L);return state;
    }
    // The guest runner force-stops the target BETWEEN instrumentation invocations.
    // Never force-stop the instrumented process from inside itself.
    private JSONObject restartTargetAndCheckSaf() throws Exception {
        ClassLoader loader=getTargetContext().getClassLoader();Class<?> type=Class.forName("com.carweb.tvb.DownloadCenter",true,loader);
        Object center=type.getMethod("get",android.content.Context.class).invoke(null,getTargetContext());
        String tree=(String)type.getMethod("treeUri").invoke(center);int dest=(Integer)type.getMethod("destination").invoke(center);
        boolean persisted=false;
        for(android.content.UriPermission p:getTargetContext().getContentResolver().getPersistedUriPermissions())
            if(tree.equals(p.getUri().toString())&&p.isReadPermission()&&p.isWritePermission())persisted=true;
        JSONObject state=new JSONObject();state.put("tree",tree);state.put("destination",dest);state.put("persistedReadWriteGrant",persisted);
        state.put("pid",android.os.Process.myPid());state.put("pass",tree.contains("CarBrowserAudit620")&&dest==2&&persisted);return state;
    }
    private AccessibilityNodeInfo find(AccessibilityNodeInfo n,String target) {
        if(n==null) return null;
        String text=n.getText()==null?"":n.getText().toString(),desc=n.getContentDescription()==null?"":n.getContentDescription().toString();
        boolean prefix=target.endsWith("*");String wanted=prefix?target.substring(0,target.length()-1):target;
        if(n.isVisibleToUser() && (prefix?(text.startsWith(wanted)||desc.startsWith(wanted)):(wanted.equals(text)||wanted.equals(desc))))return n;
        for(int i=0;i<n.getChildCount();i++){AccessibilityNodeInfo r=find(n.getChild(i),target);if(r!=null)return r;}
        return null;
    }
    private void key(int key){sendKeyDownUpSync(key);}
    private void tap(float x,float y,int hold){long t=SystemClock.uptimeMillis();motion(t,t,MotionEvent.ACTION_DOWN,x,y);SystemClock.sleep(hold);motion(t,SystemClock.uptimeMillis(),MotionEvent.ACTION_UP,x,y);}
    private void motion(long down,long now,int action,float x,float y){MotionEvent e=MotionEvent.obtain(down,now,action,x,y,0);e.setSource(InputDevice.SOURCE_TOUCHSCREEN);getUiAutomation().injectInputEvent(e,true);e.recycle();}
    private JSONObject capture(String name) throws Exception {
        JSONObject state=new JSONObject();JSONArray nodes=new JSONArray();walk(getUiAutomation().getRootInActiveWindow(),nodes,0);state.put("nodes",nodes);
        final JSONArray nativeViews=new JSONArray();runOnMainSync(()-> {try{walkViews(activity.getWindow().getDecorView(),nativeViews);}catch(Throwable ignored){}});state.put("nativeViews",nativeViews);
        Bitmap bitmap=getUiAutomation().takeScreenshot();
        if(bitmap==null)throw new Exception("No pixels");state.put("width",bitmap.getWidth());state.put("height",bitmap.getHeight());
        try(FileOutputStream stream=new FileOutputStream(new File(out,name+".png"))){bitmap.compress(Bitmap.CompressFormat.PNG,100,stream);}bitmap.recycle();
        write(new File(out,name+".json"),state);return state;
    }
    private void walk(AccessibilityNodeInfo n,JSONArray rows,int depth) throws Exception {
        if(n==null||depth>30||rows.length()>600)return;
        if(n.isVisibleToUser()) {JSONObject r=new JSONObject();r.put("text",n.getText());r.put("desc",n.getContentDescription());r.put("class",n.getClassName());r.put("package",n.getPackageName());r.put("clickable",n.isClickable());r.put("checked",n.isChecked());r.put("enabled",n.isEnabled());Rect b=new Rect();n.getBoundsInScreen(b);r.put("bounds",new JSONArray(new int[]{b.left,b.top,b.right,b.bottom}));rows.put(r);}
        for(int i=0;i<n.getChildCount();i++)walk(n.getChild(i),rows,depth+1);
    }
    private void walkViews(View v,JSONArray rows)throws Exception {
        if(v.getVisibility()!=View.VISIBLE)return;
        if(v instanceof TextView) {TextView t=(TextView)v;JSONObject r=new JSONObject();r.put("text",t.getText());r.put("textPx",t.getTextSize());r.put("color",String.format("#%08X",t.getCurrentTextColor()));int[] p=new int[2];v.getLocationOnScreen(p);r.put("bounds",new JSONArray(new int[]{p[0],p[1],p[0]+v.getWidth(),p[1]+v.getHeight()}));rows.put(r);}
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int i=0;i<g.getChildCount();i++)walkViews(g.getChildAt(i),rows);}
    }
    private void write(File f,JSONObject data)throws Exception{try(FileOutputStream stream=new FileOutputStream(f)){stream.write(data.toString(2).getBytes(StandardCharsets.UTF_8));}}
}
