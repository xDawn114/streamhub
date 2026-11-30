package com.limelight.streamhub;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;

/** The local code form validates its fields before the activity starts a binding request. */
final class HubShortCodeForm {
    private HubShortCodeForm() {}

    static final class Input {
        final String address, code;

        Input(String address, String code) {
            this.address = address;
            this.code = code;
        }
    }

    static Input read(EditText bindingAddressInput, EditText bindingCodeInput) {
        String address = bindingAddressInput.getText().toString().trim();
        String code = bindingCodeInput.getText().toString().trim();
        if (!HubLanDiscovery.localIpv4(address)) {
            bindingAddressInput.setError("请输入有效的局域网 IPv4 地址");
            bindingAddressInput.requestFocus();
            return null;
        }
        if (!code.matches("[0-9]{6}")) {
            bindingCodeInput.setError("请输入六位数字");
            bindingCodeInput.requestFocus();
            return null;
        }
        return new Input(address, code);
    }

    static EditText style(EditText code) {
        code.setInputType(InputType.TYPE_CLASS_NUMBER);
        code.setFilters(new InputFilter[] {new InputFilter.LengthFilter(6)});
        code.setHint("输入六位数字");
        code.setSingleLine(true);
        code.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        code.setTextSize(22);
        code.setTypeface(Typeface.MONOSPACE);
        code.setLetterSpacing(0f);
        code.setMinimumHeight(HubUiKit.dp(code.getContext(), 64));
        return code;
    }

    static void sizeDialog(Context context, AlertDialog dialog, int windowWidth) {
        Window window = dialog.getWindow();
        if (window == null) return;
        window.setLayout(
                Math.max(
                        1,
                        Math.min(
                                HubUiKit.dp(context, 560), windowWidth - HubUiKit.dp(context, 40))),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }
}
