package com.limelight.streamhub;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;

/** Uses the browser's existing sign-in session without reading its cookies. */
public final class HubBrowserAuthorization {
    private HubBrowserAuthorization() { }

    public static Intent returnIntent(Context context) {
        return new Intent(context, HubActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    public static Intent open(Context context, HubTransports.Settings settings, String authorizationUrl) {
        String safe = HubTransports.authorizationUrl(settings, authorizationUrl);
        if (safe.isEmpty()) throw new IllegalArgumentException("授权地址未通过当前通道校验。");
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
        Bundle extras = new Bundle();
        extras.putBinder("android.support.customtabs.extra.SESSION", null);
        intent.putExtras(extras);
        intent.putExtra("androidx.browser.customtabs.extra.SHARE_STATE", 2);
        PendingIntent back = PendingIntent.getActivity(context, 47022, returnIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Bundle menu = new Bundle();
        menu.putString("android.support.customtabs.customaction.MENU_ITEM_TITLE", "打开我控制");
        menu.putParcelable("android.support.customtabs.customaction.PENDING_INTENT", back);
        ArrayList<Bundle> items = new ArrayList<>();
        items.add(menu);
        intent.putParcelableArrayListExtra("android.support.customtabs.extra.MENU_ITEMS", items);
        return intent;
    }
}
