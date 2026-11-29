package se.svahnen.transcribe;

import android.app.*;
import android.content.*;
import android.util.Log;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

/**
 * Resumes microphone capture after an app update (MY_PACKAGE_REPLACED) or a
 * reboot (BOOT_COMPLETED) when the user had recording running ("resume_wanted").
 * Android 14/15 may refuse a microphone foreground service from the background;
 * in that case a high-priority notification lets the user restart with one tap.
 */
public class ResumeReceiver extends BroadcastReceiver {
    static final String RESUME_CH="transcribe_resume";
    static final int RESUME_NOTIFY=8;

    @Override public void onReceive(Context c,Intent in){
        String a=in==null?null:in.getAction();
        if(!Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)&&!Intent.ACTION_BOOT_COMPLETED.equals(a)) return;
        SharedPreferences sp=c.getSharedPreferences("settings",Context.MODE_PRIVATE);
        // First update from a build without "resume_wanted": fall back to capture_running.
        boolean wanted=sp.contains("resume_wanted")?sp.getBoolean("resume_wanted",false):sp.getBoolean("capture_running",false);
        if(!wanted) return;
        boolean started=false;
        try{
            Intent s=new Intent(c,TranscriptionService.class).putExtra("auto_resume",true);
            ContextCompat.startForegroundService(c,s);
            started=true;
        }catch(Throwable t){Log.w("TranscribeResume","FGS start refused: "+t);}
        // If the service starts but startForeground() is refused, the service posts the prompt itself.
        if(!started) postPrompt(c);
    }

    static void postPrompt(Context c){
        try{
            NotificationManager nm=c.getSystemService(NotificationManager.class);
            NotificationChannel ch=new NotificationChannel(RESUME_CH,"Fortsätt inspelning",NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(ch);
            Intent open=new Intent(c,MainActivity.class).putExtra("resume_capture",true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi=PendingIntent.getActivity(c,8,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
            Notification n=new NotificationCompat.Builder(c,RESUME_CH)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Inspelningen stoppades")
                .setContentText("Tryck för att fortsätta")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setContentIntent(pi).addAction(0,"Fortsätt",pi)
                .setAutoCancel(true).build();
            nm.notify(RESUME_NOTIFY,n);
        }catch(Throwable t){Log.w("TranscribeResume","prompt failed",t);}
    }

    static void clearPrompt(Context c){
        try{c.getSystemService(NotificationManager.class).cancel(RESUME_NOTIFY);}catch(Throwable ignored){}
    }
}
