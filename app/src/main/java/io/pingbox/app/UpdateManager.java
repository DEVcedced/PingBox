package io.pingbox.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.view.ViewGroup;
import android.util.Log;
import org.json.JSONObject;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class UpdateManager {
    private static final String TAG="PingBox-Updater";
    private static final String RELEASE_API="https://api.github.com/repos/DEVcedced/PingBox/releases/latest";
    private final Activity activity;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private AlertDialog dialog;
    private ProgressBar progress;
    private TextView status;
    private boolean checking=false;
    private int activeSessionId=-1;
    private boolean waitingForInstaller=false;

    public UpdateManager(Activity activity){this.activity=activity;}

    public void onHostResume(){
        if(!waitingForInstaller || activeSessionId<0)return;
        try{
            PackageInstaller.SessionInfo info=activity.getPackageManager().getPackageInstaller().getSessionInfo(activeSessionId);
            if(info==null || !info.isActive()){
                waitingForInstaller=false;
                activeSessionId=-1;
                if(dialog!=null && dialog.isShowing())dialog.dismiss();
                dialog=null; progress=null; status=null;
            }
        }catch(Exception e){Log.w(TAG,"Unable to refresh installer state",e);}
    }

    public void check(boolean userInitiated){
        if(checking || activity.isFinishing()) return;
        checking=true;
        worker.execute(()->{
            try{
                HttpURLConnection c=(HttpURLConnection)new URL(RELEASE_API).openConnection();
                c.setConnectTimeout(10000); c.setReadTimeout(15000);
                c.setRequestProperty("Accept","application/vnd.github+json");
                c.setRequestProperty("User-Agent","PingBox-Android-Updater");
                int apiStatus=c.getResponseCode();
                if(apiStatus!=200)throw new java.io.IOException("Release service returned HTTP "+apiStatus);
                java.io.ByteArrayOutputStream jsonBytes=new java.io.ByteArrayOutputStream();
                try(InputStream jsonIn=c.getInputStream()){byte[] jsonBuffer=new byte[8192];int jsonRead;while((jsonRead=jsonIn.read(jsonBuffer))!=-1)jsonBytes.write(jsonBuffer,0,jsonRead);}
                JSONObject release=new JSONObject(jsonBytes.toString("UTF-8"));
                c.disconnect();
                String body=release.optString("body","");
                int remoteCode=parseInt(body,"versionCode=",0);
                String remoteName=parseString(body,"versionName=",release.optString("tag_name",""));
                String apkUrl=null;
                String apkDigest=null;
                long apkSize=-1L;
                org.json.JSONArray assets=release.optJSONArray("assets");
                if(assets!=null) for(int i=0;i<assets.length();i++){
                    JSONObject a=assets.optJSONObject(i);
                    String assetName=a==null?"":a.optString("name","");
                    if(a!=null && assetName.startsWith("PingBox-") && assetName.endsWith("-release.apk")){
                        apkUrl=a.optString("browser_download_url","");
                        apkDigest=a.optString("digest","");
                        apkSize=a.optLong("size",-1L);
                        break;
                    }
                }
                if(apkUrl==null || apkUrl.isEmpty() || apkDigest==null || !apkDigest.matches("sha256:[0-9a-fA-F]{64}")
                    || apkSize<=0 || apkSize>300L*1024L*1024L)
                    throw new java.io.IOException("The latest release is missing valid APK integrity metadata");
                PackageInfo p=activity.getPackageManager().getPackageInfo(activity.getPackageName(),0);
                int local=Build.VERSION.SDK_INT>=28?p.getLongVersionCode()>(long)Integer.MAX_VALUE?Integer.MAX_VALUE:(int)p.getLongVersionCode():p.versionCode;
                if(apkUrl!=null){
                    UriCheck.requireTrustedReleaseAsset(apkUrl);
                }
                String finalUrl=apkUrl;
                String finalDigest=apkDigest;
                long finalSize=apkSize;
                main.post(()->{
                    checking=false;
                    if(remoteCode>local && finalUrl!=null && !finalUrl.isEmpty()) showAvailable(remoteName,remoteCode,finalUrl,finalDigest,finalSize);
                    else if(userInitiated) new AlertDialog.Builder(activity).setTitle("PingBox is up to date").setMessage("You already have the latest version installed.").setPositiveButton("OK",null).show();
                });
            }catch(Exception e){
                Log.w(TAG,"Update check failed",e);
                main.post(()->{checking=false;if(userInitiated)new AlertDialog.Builder(activity).setTitle("Can't check for updates").setMessage("Please check your internet connection and try again.").setPositiveButton("OK",null).show();});
            }
        });
    }

    private static final class UriCheck {
        static void requireTrustedReleaseAsset(String value)throws java.io.IOException{
            try{
                java.net.URI uri=new java.net.URI(value);
                String host=uri.getHost();
                boolean githubRelease=host!=null && host.equalsIgnoreCase("github.com")
                    && uri.getPath()!=null && uri.getPath().startsWith("/DEVcedced/PingBox/releases/download/");
                boolean githubAsset=host!=null && host.equalsIgnoreCase("release-assets.githubusercontent.com");
                if(!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo()!=null || !(githubRelease || githubAsset))
                    throw new java.io.IOException("Untrusted update download address");
            }catch(java.net.URISyntaxException e){throw new java.io.IOException("Invalid update download address",e);}
        }
    }

    private static Set<String> signerDigests(PackageInfo info)throws Exception{
        android.content.pm.Signature[] signatures=null;
        if(Build.VERSION.SDK_INT>=28 && info.signingInfo!=null){
            signatures=info.signingInfo.hasMultipleSigners()
                ? info.signingInfo.getApkContentsSigners()
                : info.signingInfo.getSigningCertificateHistory();
        }else if(info.signatures!=null){
            signatures=info.signatures;
        }
        if(signatures==null || signatures.length==0)throw new java.io.IOException("APK signing certificate is missing");
        Set<String> result=new HashSet<>();
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        for(android.content.pm.Signature signature:signatures){
            byte[] hash=digest.digest(signature.toByteArray());
            StringBuilder hex=new StringBuilder();
            for(byte b:hash)hex.append(String.format(java.util.Locale.US,"%02x",b&0xff));
            result.add(hex.toString());
        }
        return result;
    }

    private void verifyDownloadedApk(File apk,int expectedVersionCode,String expectedVersionName)throws Exception{
        int flags=Build.VERSION.SDK_INT>=28
            ? PackageManager.GET_SIGNING_CERTIFICATES
            : PackageManager.GET_SIGNATURES;
        PackageInfo downloaded=activity.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(),flags);
        if(downloaded==null || !activity.getPackageName().equals(downloaded.packageName))
            throw new java.io.IOException("Downloaded APK is not a PingBox package");
        long downloadedCode=Build.VERSION.SDK_INT>=28?downloaded.getLongVersionCode():downloaded.versionCode;
        if(expectedVersionCode<=0 || downloadedCode!=expectedVersionCode)
            throw new java.io.IOException("Downloaded APK version does not match the published release metadata");
        if(expectedVersionName==null || expectedVersionName.isEmpty() || !expectedVersionName.equals(downloaded.versionName))
            throw new java.io.IOException("Downloaded APK version name does not match the published release metadata");
        PackageInfo installed=activity.getPackageManager().getPackageInfo(activity.getPackageName(),flags);
        if(!signerDigests(installed).equals(signerDigests(downloaded)))
            throw new java.io.IOException("Downloaded APK signing identity does not match this installation");
    }

    private static int parseInt(String source,String key,int fallback){
        try{
            int start=source.indexOf(key);
            if(start<0)return fallback;
            start+=key.length();
            int end=source.indexOf('\n',start);
            return Integer.parseInt(source.substring(start,end<0?source.length():end).trim());
        }catch(Exception e){return fallback;}
    }
    private static String parseString(String source,String key,String fallback){
        int start=source.indexOf(key);
        if(start<0)return fallback;
        start+=key.length();
        int end=source.indexOf('\n',start);
        String value=source.substring(start,end<0?source.length():end).trim();
        return value.isEmpty()?fallback:value;
    }

    private void showAvailable(String version,int code,String url,String expectedDigest,long expectedSize){
        if(activity.isFinishing())return;
        new AlertDialog.Builder(activity).setTitle("Update available")
            .setMessage("PingBox "+version+" is ready. Download and install the update without manually finding another APK.")
            .setNegativeButton("Later",null).setPositiveButton("Update now",(d,w)->download(url,version,code,expectedDigest,expectedSize)).show();
    }

    private void download(String url,String version,int expectedVersionCode,String expectedDigest,long expectedSize){
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.O && !activity.getPackageManager().canRequestPackageInstalls()){
            new AlertDialog.Builder(activity).setTitle("Allow PingBox to install updates")
                .setMessage("Android needs permission to install an update downloaded by PingBox. Enable Allow from this source, then return to PingBox and tap Update now again.")
                .setNegativeButton("Cancel",null)
                .setPositiveButton("Open settings",(d,w)->{
                    try{Intent settings=new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,android.net.Uri.parse("package:"+activity.getPackageName()));activity.startActivity(settings);}
                    catch(Exception e){Log.w(TAG,"Unable to open install permission settings",e);}
                }).show();
            return;
        }
        LinearLayout box=new LinearLayout(activity);box.setOrientation(LinearLayout.VERTICAL);box.setPadding(48,28,48,20);
        status=new TextView(activity);status.setText("Preparing secure download…");
        progress=new ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal);progress.setMax(100);
        LinearLayout.LayoutParams pp=new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);pp.topMargin=22;
        box.addView(status);box.addView(progress,pp);
        dialog=new AlertDialog.Builder(activity).setTitle("Updating PingBox").setView(box).setCancelable(false).create();dialog.show();
        worker.execute(()->{
            int sessionId=-1;
            File temp=null;
            HttpURLConnection c=null;
            try{
                UriCheck.requireTrustedReleaseAsset(url);
                c=(HttpURLConnection)new URL(url).openConnection();
                c.setConnectTimeout(15000);c.setReadTimeout(30000);c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent","PingBox-Android-Updater");
                int downloadStatus=c.getResponseCode();
                if(downloadStatus!=200)throw new java.io.IOException("APK download returned HTTP "+downloadStatus);
                UriCheck.requireTrustedReleaseAsset(c.getURL().toString());
                long length=c.getContentLengthLong();
                if(length==0 || length>300L*1024L*1024L || expectedSize<=0 || expectedSize>300L*1024L*1024L)
                    throw new java.io.IOException("APK size is invalid or exceeds the 300 MB safety limit");
                if(length>0 && length!=expectedSize)throw new java.io.IOException("Downloaded APK size does not match release metadata");
                MessageDigest fileDigest=MessageDigest.getInstance("SHA-256");
                temp=File.createTempFile("pingbox-update-",".apk",activity.getCacheDir());
                long total=0;
                try(InputStream in=c.getInputStream();FileOutputStream out=new FileOutputStream(temp)){
                    byte[] buffer=new byte[64*1024];int n;
                    while((n=in.read(buffer))!=-1){
                        total+=n;
                        if(total>300L*1024L*1024L)throw new java.io.IOException("APK exceeds the 300 MB safety limit");
                        fileDigest.update(buffer,0,n);
                        out.write(buffer,0,n);
                        final int pct=expectedSize>0?(int)Math.min(99,total*100/expectedSize):-1;
                        main.post(()->{if(progress!=null && status!=null){if(pct>=0){progress.setIndeterminate(false);progress.setProgress(pct);status.setText("Downloading update… "+pct+"%");}else{progress.setIndeterminate(true);status.setText("Downloading update…");}}});
                    }
                    out.getFD().sync();
                }
                if(total<=0 || total!=expectedSize || (length>0 && total!=length))
                    throw new java.io.IOException("The downloaded APK is incomplete or its size does not match release metadata");
                StringBuilder actualDigest=new StringBuilder("sha256:");
                for(byte b:fileDigest.digest())actualDigest.append(String.format(java.util.Locale.US,"%02x",b&0xff));
                if(!actualDigest.toString().equalsIgnoreCase(expectedDigest))
                    throw new java.io.IOException("Downloaded APK SHA-256 does not match GitHub release metadata");
                if(c!=null){c.disconnect();c=null;}
                main.post(()->{if(status!=null)status.setText("Verifying PingBox package and signing identity…");});
                verifyDownloadedApk(temp,expectedVersionCode,version);
                PackageInstaller installer=activity.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params=new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.S)params.setAppPackageName(activity.getPackageName());
                sessionId=installer.createSession(params);
                activeSessionId=sessionId;
                try(PackageInstaller.Session session=installer.openSession(sessionId);
                    InputStream in=new FileInputStream(temp);
                    OutputStream out=session.openWrite("pingbox-update.apk",0,total)){
                    byte[] buffer=new byte[64*1024];int n;
                    while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
                    session.fsync(out);
                    main.post(()->{if(status!=null)status.setText("Verified. Opening Android installer…");if(progress!=null)progress.setProgress(100);});
                    Intent callback=new Intent(activity,InstallStatusReceiver.class).setAction(InstallStatusReceiver.ACTION_INSTALL_STATUS);
                    int flags=PendingIntent.FLAG_UPDATE_CURRENT|(Build.VERSION.SDK_INT>=23?PendingIntent.FLAG_MUTABLE:0);
                    PendingIntent pending=PendingIntent.getBroadcast(activity,sessionId,callback,flags);
                    session.commit(pending.getIntentSender());
                    waitingForInstaller=true;
                }
                main.post(()->{if(status!=null)status.setText("Waiting for Android to confirm installation…");});
            }catch(Exception e){
                Log.e(TAG,"Update download/install failed",e);
                if(sessionId>=0)try{activity.getPackageManager().getPackageInstaller().abandonSession(sessionId);}catch(Exception ignored){}
                waitingForInstaller=false;activeSessionId=-1;
                main.post(()->{if(dialog!=null&&dialog.isShowing())dialog.dismiss();new AlertDialog.Builder(activity).setTitle("Update failed").setMessage("PingBox couldn't verify or complete this update. Your current installation has not been replaced.").setPositiveButton("OK",null).show();});
            }finally{
                if(c!=null)c.disconnect();
                if(temp!=null && temp.exists() && !temp.delete())Log.w(TAG,"Unable to remove temporary update file");
            }
        });
    }
}
