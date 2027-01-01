package io.pingbox.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.util.Log;
import android.widget.Toast;

/**
 * Receives the result of the user-confirmed PackageInstaller session.
 */
public final class InstallResultReceiver extends BroadcastReceiver {
    public static final String ACTION_INSTALL_STATUS = "io.pingbox.app.INSTALL_STATUS";
    private static final String TAG = "PingBox-Installer";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_INSTALL_STATUS.equals(intent.getAction())) return;

        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation;
            if (Build.VERSION.SDK_INT >= 33) {
                confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            } else {
                //noinspection deprecation
                confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            }
            if (confirmation != null) {
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirmation);
                } catch (Exception error) {
                    Log.e(TAG, "Unable to open Android installation confirmation", error);
                    Toast.makeText(context,
                            "Open Android notifications to continue installing the PingBox update.",
                            Toast.LENGTH_LONG).show();
                }
            }
            return;
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(context, "PingBox update installed successfully.",
                    Toast.LENGTH_LONG).show();
        } else {
            String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Log.e(TAG, "Installation failed: status=" + status + " message=" + message);
            Toast.makeText(context,
                    "PingBox update was not installed. " + (message == null ? "" : message),
                    Toast.LENGTH_LONG).show();
        }
    }
}
