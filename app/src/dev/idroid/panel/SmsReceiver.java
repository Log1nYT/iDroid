// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;

import java.util.LinkedHashMap;
import java.util.Map;

/** Each SMS that reaches the phone, to iOS (SmsLink): Android's own SMS app keeps it as ever. */
public final class SmsReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        if (!Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) return;
        SmsMessage[] parts = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        if (parts == null) return;
        Map<String, StringBuilder> bodies = new LinkedHashMap<>();
        for (SmsMessage m : parts) {
            if (m == null) continue;
            String from = m.getDisplayOriginatingAddress();
            if (from == null) from = "";
            StringBuilder b = bodies.get(from);
            if (b == null) bodies.put(from, b = new StringBuilder());
            String body = m.getDisplayMessageBody();
            if (body != null) b.append(body);
        }
        for (Map.Entry<String, StringBuilder> e : bodies.entrySet())
            SmsLink.incoming(c, e.getKey(), e.getValue().toString());
    }
}
