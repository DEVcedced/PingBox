package io.pingbox.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.util.Log;
import android.widget.Toast;

public class InstallStatusReceiver extends BroadcastReceiver {
    public static final String ACTION_INSTALL_STATUS="io.pingbox.app.UPDATE_INSTALL_STATUS";

    @Override public void onReceive(Context context,Intent intent){
        if(intent==null || !ACTION_INSTALL_STATUS.equals(intent.getAction())){
            Log.w("PingBox-Updater","Ignored unexpected installer callback");
            return;
        }
        int status=intent.getIntExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_FAILURE);
        String message=intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if(status==PackageInstaller.STATUS_PENDING_USER_ACTION){
            Intent confirm;
            if(Build.VERSION.SDK_INT>=33){
                confirm=intent.getParcelableExtra(Intent.EXTRA_INTENT,Intent.class);
            }else{
                confirm=(Intent)intent.getParcelableExtra(Intent.EXTRA_INTENT);
            }
            if(confirm==null){
                Log.e("PingBox-Updater","Android installer did not provide its confirmation screen");
                Toast.makeText(context,"Android couldn't open the installation confirmation. Open PingBox and check for updates again.",Toast.LENGTH_LONG).show();
                return;
            }
            try{
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(confirm);
            }catch(Exception e){
                Log.e("PingBox-Updater","Unable to open Android installation confirmation",e);
                Toast.makeText(context,"Unable to open Android's installation confirmation. Please try the update again.",Toast.LENGTH_LONG).show();
            }
        }else if(status==PackageInstaller.STATUS_SUCCESS){
            Toast.makeText(context,"PingBox updated successfully.",Toast.LENGTH_LONG).show();
        }else{
            Log.e("PingBox-Updater","Install failed: "+status+" "+message);
            String detail=(message==null || message.trim().isEmpty())?"":(" "+message);
            Toast.makeText(context,"PingBox update was not installed."+detail,Toast.LENGTH_LONG).show();
        }
    }
}
