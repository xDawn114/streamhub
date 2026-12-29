package com.limelight.streamhub;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/** Inactive PCs share an atomic commit with the legacy active-PC projection. */
final class HubBindings {
    private static final String ARCHIVE = "savedBindingsV1";

    static final class Device {
        final String id, name;
        final boolean active;

        Device(String id, String name, boolean active) {
            this.id = id;
            this.name = name;
            this.active = active;
        }
    }

    private final SharedPreferences preferences;

    HubBindings(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    private static boolean scoped(String key) {
        switch (key) {
            case "invitation":
            case "deviceId":
            case "deviceName":
            case "hosts":
            case "lastHost":
            case "lastMode":
            case "lastLink":
            case "hostPolicyOwner":
            case "hostPolicyMode":
            case "hostPolicySnapshot":
            case "hostDeviceMetadata":
            case "hostPcRequestAutoOrientation":
            case "sessionDiagnostics":
            case "sessionFailures":
                return true;
            default:
                return key.startsWith("cert-") || key.startsWith("seen-") || key.startsWith("network-");
        }
    }

    private JSONObject current() throws JSONException {
        JSONObject result = new JSONObject();
        for (Map.Entry<String, ?> entry : preferences.getAll().entrySet())
            if (scoped(entry.getKey())) result.put(entry.getKey(), entry.getValue());
        return result;
    }

    private JSONObject archive() throws JSONException {
        JSONObject result = new JSONObject(preferences.getString(ARCHIVE, "{}"));
        for (Iterator<String> ids = result.keys(); ids.hasNext();) {
            String id = ids.next();
            JSONObject entry = result.getJSONObject(id);
            if (id.isEmpty() || id.length() > 128 || !id.equals(entry.get("deviceId"))
                    || !(entry.get("invitation") instanceof String)
                    || entry.getString("invitation").isEmpty()) throw new JSONException("Invalid binding identity");
            for (Iterator<String> keys = entry.keys(); keys.hasNext();) {
                String key = keys.next();
                Object value = entry.get(key);
                boolean validType = key.startsWith("seen-")
                        ? value instanceof Long || value instanceof Integer : value instanceof String;
                if (!scoped(key) || !validType)
                    throw new JSONException("Invalid binding field");
            }
        }
        return result;
    }

    private static IllegalStateException invalidArchive() {
        return new IllegalStateException("已保存的电脑记录无法读取，原记录未更改。");
    }

    List<Device> devices() {
        try {
            JSONObject saved = archive();
            JSONObject active = current();
            String activeId = active.optString("deviceId");
            List<Device> result = new ArrayList<>();
            if (!activeId.isEmpty() && !active.optString("invitation").isEmpty())
                result.add(new Device(activeId, active.optString("deviceName", "我的电脑"), true));
            for (Iterator<String> ids = saved.keys(); ids.hasNext();) {
                String id = ids.next();
                if (!id.equals(activeId))
                    result.add(new Device(id, saved.getJSONObject(id).optString("deviceName", "我的电脑"), false));
            }
            return result;
        } catch (JSONException error) {
            throw invalidArchive();
        }
    }

    String sealedTrust(String id) {
        try {
            if (id.equals(preferences.getString("deviceId", "")))
                return preferences.getString("invitation", "");
            JSONObject entry = archive().optJSONObject(id);
            return entry == null ? "" : entry.getString("invitation");
        } catch (JSONException error) {
            throw invalidArchive();
        }
    }

    private void saveCurrent(JSONObject saved) throws JSONException {
        JSONObject active = current();
        if (!active.optString("deviceId").isEmpty() && !active.optString("invitation").isEmpty())
            saved.put(active.getString("deviceId"), active);
    }

    private void project(SharedPreferences.Editor edit, JSONObject target) throws JSONException {
        for (String key : preferences.getAll().keySet()) if (scoped(key)) edit.remove(key);
        for (Iterator<String> keys = target.keys(); keys.hasNext();) {
            String key = keys.next();
            Object value = target.get(key);
            if (value instanceof String) edit.putString(key, (String) value);
            else if (value instanceof Number) edit.putLong(key, ((Number) value).longValue());
        }
    }

    /** Stage only: the caller commits archive and authenticated replacement together. */
    void prepareBinding(SharedPreferences.Editor edit, String id) {
        try {
            JSONObject saved = archive();
            saveCurrent(saved);
            JSONObject target = saved.optJSONObject(id);
            project(edit, target == null ? new JSONObject() : target);
            saved.remove(id);
            edit.putString(ARCHIVE, saved.toString());
        } catch (JSONException error) {
            throw invalidArchive();
        }
    }

    void select(String id) {
        synchronized (HubStore.class) {
            if (id.equals(preferences.getString("deviceId", ""))) return;
            try {
                JSONObject saved = archive();
                JSONObject target = saved.optJSONObject(id);
                if (target == null) throw new IllegalArgumentException("这台电脑已不在绑定列表中。");
                saveCurrent(saved);
                saved.remove(id);
                SharedPreferences.Editor edit = preferences.edit();
                project(edit, target);
                edit.putString(ARCHIVE, saved.toString())
                        .putString("bindingRevision", java.util.UUID.randomUUID().toString());
                if (!edit.commit()) throw new IllegalStateException("电脑切换未保存，请重试。");
            } catch (JSONException error) {
                throw invalidArchive();
            }
        }
    }

    void removeCurrent() {
        synchronized (HubStore.class) {
            try {
                JSONObject saved = archive();
                saved.remove(preferences.getString("deviceId", ""));
                JSONObject target = new JSONObject();
                Iterator<String> ids = saved.keys();
                if (ids.hasNext()) {
                    String next = ids.next();
                    target = saved.getJSONObject(next);
                    saved.remove(next);
                }
                SharedPreferences.Editor edit = preferences.edit();
                project(edit, target);
                edit.putString(ARCHIVE, saved.toString())
                        .putString("bindingRevision", java.util.UUID.randomUUID().toString());
                if (!edit.commit()) throw new IllegalStateException("电脑绑定未移除，请重试。");
            } catch (JSONException error) {
                throw invalidArchive();
            }
        }
    }
}
