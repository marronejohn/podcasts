package au.com.jmarrone.podcasts;

import android.content.Intent;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.util.HashMap;

// Phone-side pause for watch fitness alerts: the alert sound comes out of the
// watch's own speaker so the phone never sees it and audio focus never fires.
// When the alert also posts as a notification on the phone (Samsung Health and
// friends), this service catches it, pauses playback, and resumes when the
// alert notification is dismissed/cleared. Gated on the notifPause pref.
public class PodNotifListener extends NotificationListenerService {
    private static final String[] PKGS = {
        "com.sec.android.app.shealth",        // Samsung Health (classic pkg)
        "com.samsung.android.service.health"  // Samsung Health (newer One UI pkg)
    };
    private final HashMap<String, Boolean> active = new HashMap<String, Boolean>();

    private boolean matches(String pkg) {
        if (pkg == null) return false;
        for (String p : PKGS) if (pkg.equals(p)) return true;
        return false;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            if (sbn == null) return;
            if (!matches(sbn.getPackageName())) return;
            if (!Pod.prefs(this).getBoolean("notifPause", false)) return;
            boolean first = active.isEmpty();
            active.put(sbn.getKey(), Boolean.TRUE);
            if (first && "playing".equals(Pod.prefs(this).getString("np_state", "stopped"))) {
                startService(new Intent(this, PlaybackService.class).setAction(PlaybackService.ACTION_NOTIF_PAUSE));
            }
        } catch (Throwable t) { }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        try {
            if (sbn == null) return;
            if (!matches(sbn.getPackageName())) return;
            active.remove(sbn.getKey());
            if (active.isEmpty() && Pod.prefs(this).getBoolean("notifPause", false)) {
                startService(new Intent(this, PlaybackService.class).setAction(PlaybackService.ACTION_NOTIF_RESUME));
            }
        } catch (Throwable t) { }
    }
}
