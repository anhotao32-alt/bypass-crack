package vn.huyvip.phonecare;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/** Nhắc chăm sóc máy mỗi tuần. Chỉ hiện thông báo, KHÔNG tự xóa/tối ưu gì cả. Cũng đặt lại lịch sau khi khởi động máy. */
public class ReminderReceiver extends BroadcastReceiver {
    static final String CH = "huy_remind";
    static final long WEEK = 7L * 24 * 3600 * 1000;

    static PendingIntent pi(Context c) {
        Intent i = new Intent(c, ReminderReceiver.class).setAction("vn.huyvip.phonecare.REMIND");
        return PendingIntent.getBroadcast(c, 77, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void schedule(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.setInexactRepeating(AlarmManager.RTC, System.currentTimeMillis() + WEEK, WEEK, pi(c));
    }

    static void cancel(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(pi(c));
    }

    @Override
    public void onReceive(Context c, Intent in) {
        SharedPreferences sp = c.getSharedPreferences("huyphonecare", Context.MODE_PRIVATE);
        if (!sp.getBoolean("remind_on", false)) return;
        if (Intent.ACTION_BOOT_COMPLETED.equals(in.getAction())) { schedule(c); return; }
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel(CH, "Nhắc chăm sóc máy", NotificationManager.IMPORTANCE_DEFAULT));
        PendingIntent open = PendingIntent.getActivity(c, 78, new Intent(c, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new android.app.Notification.Builder(c, CH) : new android.app.Notification.Builder(c);
        b.setSmallIcon(android.R.drawable.ic_menu_manage).setContentTitle("Đến lúc chăm sóc máy")
                .setContentText("Mở Huy Phone Care để dọn rác và giải phóng RAM. App chỉ nhắc, không tự xóa gì.")
                .setContentIntent(open).setAutoCancel(true);
        nm.notify(7001, b.build());
    }
}
