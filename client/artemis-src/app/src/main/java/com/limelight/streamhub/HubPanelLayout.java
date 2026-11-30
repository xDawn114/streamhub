package com.limelight.streamhub;

import android.content.Context;
import android.content.SharedPreferences;

/** Both entry points use one preference; it changes local controls, never stream parameters. */
final class HubPanelLayout {
    static final String SIDE="side", BARS="bars", FLOAT="float";
    static final String[] VALUES={SIDE,BARS,FLOAT};
    static final String[] LABELS={"侧边展开","黑边展开","自由浮动"};
    private static final String[] DESCRIPTIONS={"侧边展开 · 横屏时向左或右展开","黑边展开 · 优先利用画面上下留白","自由浮动 · 拖动并记住面板位置"};
    private HubPanelLayout(){}
    static SharedPreferences prefs(Context context){return context.getSharedPreferences("streamhub_controls",Context.MODE_PRIVATE);}
    static String mode(Context context){
        String value=prefs(context).getString("panel_layout",BARS);
        for(String valid:VALUES)if(valid.equals(value))return valid;
        return BARS;
    }
    static String label(Context context){for(int i=0;i<VALUES.length;i++)if(VALUES[i].equals(mode(context)))return LABELS[i];return LABELS[1];}
    static void show(android.app.Activity activity,Runnable changed){
        int selected=java.util.Arrays.asList(VALUES).indexOf(mode(activity));
        HubStreamUi.hubDialog(activity).setTitle("面板展开方式")
            .setSingleChoiceItems(DESCRIPTIONS,selected,(d,w)->{
                if(save(activity,w)){d.dismiss();changed.run();}
                else ((android.app.AlertDialog)d).getListView().setItemChecked(selected,true);
            }).setNegativeButton("取消",null).show();
    }

    static android.view.View inline(Context context, Runnable changed) {
        return HubStreamPage.choiceList(HubStreamUi.context(context), LABELS,
                java.util.Arrays.asList(VALUES).indexOf(mode(context)), index -> {
                    if (save(context, index)) changed.run();
                });
    }

    private static boolean save(Context context, int index) {
        String previous = mode(context);
        if (prefs(context).edit().putString("panel_layout", VALUES[index]).commit()) return true;
        prefs(context).edit().putString("panel_layout", previous).commit();
        android.widget.Toast.makeText(context, "展开方式未保存，请重试", android.widget.Toast.LENGTH_LONG).show();
        return false;
    }
}
