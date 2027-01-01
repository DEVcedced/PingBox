package io.pingbox.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;
import android.widget.Toast;

public class InstallStatusReceiver extends BroadcastReceiver {
    public static final String ACTION_INSTALL_STATUS="io.pingbox.app.UPDATE_INSTALL_STATUS";
    @Override public void onReceive(Context context,Intent intent){
        int status=intent.getIntExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_FAILURE);
        String message=intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if(status==PackageInstaller.STATUS_PENDING_USER_ACTION){
            Intent confirm=(Intent)intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if(confirm!=null){confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);context.startActivity(confirm);}
        }else if(status==PackageInstaller.STATUS_SUCCESS){
            Toast.makeText(context,"PingBox updated successfully.",Toast.LENGTH_LONG).show();
        }else{
            Log.e("PingBox-Updater","Install failed: "+status+" "+message);
            Toast.makeText(context,"PingBox update was not installed. "+(message==null?"":message),Toast.LENGTH_LONG).show();
        }
    }
}
