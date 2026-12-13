package vn.huyvip.phonecare;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

/** Widget màn hình chính: bấm 1 chạm mở app và chạy tối ưu Nhanh (an toàn, có thể hoàn tác như trong app). */
public class OneTapWidget extends AppWidgetProvider {
    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        Intent i = new Intent(c, MainActivity.class).putExtra("auto", "quick").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent p = PendingIntent.getActivity(c, 79, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        for (int id : ids) {
            RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_onetap);
            v.setOnClickPendingIntent(R.id.wroot, p);
            m.updateAppWidget(id, v);
        }
    }
}
