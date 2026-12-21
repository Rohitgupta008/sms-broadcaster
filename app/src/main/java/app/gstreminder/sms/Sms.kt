package app.gstreminder.sms

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import app.gstreminder.repo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

object SmsSender {
    const val ACTION_SENT = "app.gstreminder.SMS_SENT"
    const val ACTION_DELIVERED = "app.gstreminder.SMS_DELIVERED"
    const val EXTRA_ID = "id"
    const val EXTRA_PART = "part"
    const val EXTRA_PARTS = "parts"
    /** Identifies one send attempt (the dealer's sentAt), so late reports from an older SMS are ignored. */
    const val EXTRA_TOKEN = "token"

    fun hasPermission(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun manager(context: Context, subscriptionId: Int): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) {
            val m = context.getSystemService(SmsManager::class.java)
            if (subscriptionId >= 0) m.createForSubscriptionId(subscriptionId) else m
        } else {
            if (subscriptionId >= 0) SmsManager.getSmsManagerForSubscriptionId(subscriptionId) else SmsManager.getDefault()
        }

    private fun pending(context: Context, action: String, id: Long, part: Int, parts: Int, token: Long): PendingIntent {
        val intent = Intent(action)
            .setClass(context, SmsResultReceiver::class.java)
            .setData(Uri.parse("gstreminder://sms/$action/$id/$part/$token"))
            .putExtra(EXTRA_TOKEN, token)
            .putExtra(EXTRA_ID, id)
            .putExtra(EXTRA_PART, part)
            .putExtra(EXTRA_PARTS, parts)
        // Mutable so the system can attach the delivery-report PDU.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        return PendingIntent.getBroadcast(context, (id * 16 + part).toInt(), intent, flags)
    }

    /** Hands the SMS to the phone. Results arrive later in [SmsResultReceiver]. */
    fun send(context: Context, dealerId: Long, phone: String, text: String, subscriptionId: Int, token: Long) {
        val sms = manager(context, subscriptionId)
        val parts = sms.divideMessage(text)
        val dest = "+91$phone"
        if (parts.size <= 1) {
            sms.sendTextMessage(
                dest, null, text,
                pending(context, ACTION_SENT, dealerId, 0, 1, token),
                pending(context, ACTION_DELIVERED, dealerId, 0, 1, token),
            )
        } else {
            val sent = ArrayList((0 until parts.size).map { pending(context, ACTION_SENT, dealerId, it, parts.size, token) })
            // Delivery report only for the last part.
            val delivered = ArrayList((0 until parts.size).map {
                if (it == parts.size - 1) pending(context, ACTION_DELIVERED, dealerId, it, parts.size, token) else null
            })
            sms.sendMultipartTextMessage(dest, null, parts, sent, delivered)
        }
    }

    fun hasPhonePermission(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    /**
     * Subscription id of the SIM in [slot] (0 = SIM 1, 1 = SIM 2), or -1 for the phone's default SMS
     * SIM. Needs READ_PHONE_STATE; returns null when a specific slot is asked for but can't be found.
     */
    fun subscriptionForSlot(context: Context, slot: Int): Int? {
        if (slot < 0) return -1
        if (!hasPhonePermission(context)) return null
        val sm = context.getSystemService(SubscriptionManager::class.java) ?: return null
        return runCatching { sm.getActiveSubscriptionInfoForSimSlotIndex(slot)?.subscriptionId }.getOrNull()
    }

    /** "SIM 1 – Jio" when the carrier is known, else "SIM 1". */
    fun slotLabel(context: Context, slot: Int): String {
        val base = "SIM ${slot + 1}"
        if (!hasPhonePermission(context)) return base
        val sm = context.getSystemService(SubscriptionManager::class.java) ?: return base
        val carrier = runCatching { sm.getActiveSubscriptionInfoForSimSlotIndex(slot)?.carrierName?.toString() }.getOrNull()
        return if (carrier.isNullOrBlank()) base else "$base – $carrier"
    }

    /** SIM cards available for SMS, as (subscriptionId, label). Needs READ_PHONE_STATE. */
    fun simCards(context: Context): List<Pair<Int, String>> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val sm = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        return runCatching {
            sm.activeSubscriptionInfoList.orEmpty().map {
                it.subscriptionId to "SIM ${it.simSlotIndex + 1} – ${it.carrierName ?: it.displayName}"
            }
        }.getOrDefault(emptyList())
    }
}

class SmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(SmsSender.EXTRA_ID, -1)
        if (id < 0) return
        val code = resultCode
        val part = intent.getIntExtra(SmsSender.EXTRA_PART, 0)
        val parts = intent.getIntExtra(SmsSender.EXTRA_PARTS, 1)
        val token = intent.getLongExtra(SmsSender.EXTRA_TOKEN, 0L)
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val repo = context.repo
                when (intent.action) {
                    SmsSender.ACTION_SENT -> repo.onSent(id, part, parts, code, token)
                    SmsSender.ACTION_DELIVERED -> repo.onDelivered(id, deliveryStatus(intent), token)
                }
            } finally {
                result.finish()
            }
        }
    }

    /** true = delivered, false = failed, null = unknown / still pending. */
    private fun deliveryStatus(intent: Intent): Boolean? {
        val pdu = intent.getByteArrayExtra("pdu") ?: return true
        val format = intent.getStringExtra("format")
        val msg = runCatching { SmsMessage.createFromPdu(pdu, format) }.getOrNull() ?: return true
        val status = msg.status
        return when {
            format == "3gpp2" -> true                // CDMA (rare in India): treat report as delivered
            status == 0 -> true                      // GSM: complete
            status >= 0x40 -> false                  // permanent / temporary failure, no more retries
            else -> null                             // still trying
        }
    }
}
