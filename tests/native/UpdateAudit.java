package com.carweb.audit;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/** Deterministic tests invoked against the installed production classes. */
public final class UpdateAudit {
    private static JSONArray checks;
    private static int failed;
    private UpdateAudit() { }

    private static void check(String name, boolean pass, String detail) throws Exception {
        JSONObject row = new JSONObject(); row.put("name", name); row.put("pass", pass);
        row.put("detail", detail == null ? "" : detail); checks.put(row); if (!pass) failed++;
    }
    private static String manifest(String apk, long size, String sha) {
        return "{\"version\":\"6.20\",\"versionCode\":31,\"apk\":\"" + apk + "\",\"size\":" + size
                + ",\"sha256\":\"" + sha + "\",\"notes\":\"audit\"}";
    }
    private static JSONObject parse(Method method, String json) throws Exception {
        Object result=method.invoke(null,json);Class<?> type=result.getClass();JSONObject out=new JSONObject();
        for(String field:new String[]{"tag","versionName","apkName","apkUrl","sha256","notes"})out.put(field,type.getField(field).get(result));
        out.put("versionCode",type.getField("versionCode").getInt(result));
        out.put("size",type.getField("size").getLong(result));return out;
    }

    public static JSONObject run(Context context) throws Exception {
        checks = new JSONArray(); failed = 0;
        ClassLoader loader = context.getClassLoader();
        Class<?> updater = Class.forName("com.carweb.tvb.UpdateChecker", true, loader);
        Method parse = updater.getDeclaredMethod("parseManifest", String.class); parse.setAccessible(true);
        String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        JSONObject valid = parse(parse, manifest("car-browser/car-browser-6.20.apk", 12345, sha));
        String expectedUrl="https://dl.736.de5.net/car-browser/car-browser-6.20.apk";
        check("manifest valid accepted", valid.optLong("size") == 12345
                && valid.optInt("versionCode") == 31
                && sha.equals(valid.optString("sha256"))
                && "car-browser-6.20.apk".equals(valid.optString("apkName"))
                && expectedUrl.equals(valid.optString("apkUrl")), valid.toString());
        String[] invalid = {
                manifest("https://evil.example/update.apk",12345,sha),
                manifest("car-browser/../other.apk",12345,sha),
                manifest("car-browser/car-browser.apk",12345,"not-a-sha"),
                "{\"version\":\"6.20\",\"apk\":\"car-browser/a.apk\",\"size\":1}",
                manifest("car-browser/car-browser.apk",0,sha),
                manifest("car-browser/a.apk?x=1",12345,sha),
                manifest("carclash/car-browser.apk",12345,sha)
        };
        String[] names={"foreign host","path traversal","invalid sha","missing sha","invalid size","query suffix","wrong project"};
        for(int i=0;i<invalid.length;i++){
            boolean rejected=false;try{parse(parse,invalid[i]);}catch(Throwable expected){rejected=true;}
            check("manifest rejects "+names[i],rejected,names[i]);
        }
        Method verify=updater.getMethod("verifyDownloadedArtifact",long.class,String.class,long.class,String.class);
        check("artifact exact sha and size accepted",(Boolean)verify.invoke(null,12345L,sha,12345L,sha),"exact match");
        check("artifact wrong digest rejected",!(Boolean)verify.invoke(null,12345L,sha,12345L,sha.substring(0,63)+"0"),"wrong sha");
        check("artifact wrong byte count rejected",!(Boolean)verify.invoke(null,12345L,sha,12344L,sha),"wrong size");
        check("GitHub fallback size-only rejected",!(Boolean)verify.invoke(null,12345L,"",12345L,sha),"digest required for automatic install");
        check("artifact missing expected evidence rejected",
                !(Boolean)verify.invoke(null,0L,"",12345L,sha),"no expected size or sha");
        Method compare=updater.getMethod("compareVersions",String.class,String.class);
        check("version numeric ordering",(Integer)compare.invoke(null,"6.20","6.19")>0
                &&(Integer)compare.invoke(null,"6.20","6.20.0")==0,"6.20 > 6.19");
        Method redirect=updater.getMethod("isAllowedUpdateRedirect",String.class,String.class);
        check("R2 same-host redirect accepted",(Boolean)redirect.invoke(null,
                "https://dl.736.de5.net/car-browser/a.apk","https://dl.736.de5.net/car-browser/b.apk"),"same host");
        check("GitHub asset redirect accepted",(Boolean)redirect.invoke(null,
                "https://github.com/736368217/car-browser-tvb/releases/download/v6.25/car-browser-6.25.apk",
                "https://release-assets.githubusercontent.com/assets/a"),"known asset host");
        check("update cross-host redirect rejected",!(Boolean)redirect.invoke(null,
                "https://dl.736.de5.net/car-browser/a.apk","https://evil.example/a.apk"),"cross host");
        check("update http downgrade rejected",!(Boolean)redirect.invoke(null,
                "https://dl.736.de5.net/car-browser/a.apk","http://dl.736.de5.net/car-browser/a.apk"),"https downgrade");
        Method allowed=updater.getMethod("isAllowedDownloadUrl",String.class);
        check("update non-default port rejected",!(Boolean)allowed.invoke(null,"https://dl.736.de5.net:8443/car-browser/a.apk"),"port");

        Class<?> store=Class.forName("com.carweb.tvb.SiteStore",true,loader);
        Method isHttp=store.getMethod("isHttpUrl",String.class);
        Method canonical=store.getMethod("canonical",String.class);
        check("site URL rejects missing host",!(Boolean)isHttp.invoke(null,"https://?x=1"),"missing host");
        check("site URL accepts https host",(Boolean)isHttp.invoke(null,"https://example.com/path"),"valid https");
        check("site canonical rejects non-http",((String)canonical.invoke(null,"ftp://example.com")).isEmpty(),"ftp rejected");
        Class<?> dc=Class.forName("com.carweb.tvb.DownloadCenter",true,loader);
        Method dlRedirect=dc.getMethod("isAllowedRedirect",String.class,String.class);
        check("download same-host HTTPS upgrade",(Boolean)dlRedirect.invoke(null,
                "http://example.com/a","https://example.com/a"),"same host upgrade");
        check("download cross-host redirect rejected",!(Boolean)dlRedirect.invoke(null,
                "https://example.com/a","https://other.example/a"),"cross host");
        check("download HTTPS downgrade rejected",!(Boolean)dlRedirect.invoke(null,
                "https://example.com/a","http://example.com/a"),"downgrade");
        Method limit=dc.getMethod("wouldExceedDownloadLimit",long.class,long.class);
        long max=dc.getField("MAX_DOWNLOAD_BYTES").getLong(null);
        check("download limit accepts exact cap",!(Boolean)limit.invoke(null,max-4L,4L),"exact cap");
        check("download limit rejects overflow",(Boolean)limit.invoke(null,max-4L,5L),"over cap");
        Method safe=dc.getDeclaredMethod("safeName",String.class);safe.setAccessible(true);
        String[] inputs={"short.txt","x".repeat(250),"a.txt"+"b".repeat(250),
                "x".repeat(230)+".zip","界".repeat(100)+".tar.gz",
                "x".repeat(230)+".pdf","x".repeat(230)+".verylongextension"};
        int i=0;
        for(String input:inputs){
            String result=(String)safe.invoke(null,input);int bytes=result.getBytes(StandardCharsets.UTF_8).length;
            String ext=input.substring(input.lastIndexOf('.')+1);
            boolean keepExt=input.lastIndexOf('.')<0||ext.length()>32||result.endsWith(input.substring(input.lastIndexOf('.')));
            boolean validUnicode=result.length()>0&&!Character.isHighSurrogate(result.charAt(result.length()-1));
            check("safe filename case "+(++i),bytes<=220&&keepExt&&validUnicode,bytes+" UTF-8 bytes");
        }
        JSONObject out=new JSONObject();out.put("pass",failed==0);out.put("failed",failed);out.put("checks",checks);return out;
    }
}
