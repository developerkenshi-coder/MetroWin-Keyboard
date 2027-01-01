package com.metrowin.keyboard.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import com.metrowin.keyboard.BugReport
import com.metrowin.keyboard.R
import com.metrowin.keyboard.ui.Fonts
import com.metrowin.keyboard.ui.dp
import kotlin.concurrent.thread

private fun page(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(c.dp(24f).toInt(), c.dp(8f).toInt(), c.dp(24f).toInt(), c.dp(32f).toInt()) }

private fun LinearLayout.heading(text: Int) = addView(MetroUi.label(context, context.getString(text), 26f, MetroUi.fg(context), Fonts.light(context)).apply { includeFontPadding = true; setPadding(0, context.dp(8f).toInt(), 0, context.dp(4f).toInt()) })

private fun hint(c: Context, text: Int): TextView =
    MetroUi.label(c, c.getString(text), 15f, MetroUi.subtle(c), Fonts.regular(c)).apply { includeFontPadding = true; setLineSpacing(0f, 1.15f); setPadding(0, c.dp(6f).toInt(), 0, c.dp(6f).toInt()) }

private fun LinearLayout.action(button: View) = addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(12f).toInt(); bottomMargin = topMargin })

/** The bug ticket: what to write, then a mail to the author with the log of the app attached. */
class BugFragment : Fragment() {
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val c = requireContext()
        // The id lets Android keep what was written when the phone turns.
        val field = EditText(c).apply {
            id = R.id.bug_field; hint = getString(R.string.bug_field); minLines = 4; gravity = Gravity.TOP; typeface = Fonts.regular(c)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val send = MetroUi.button(c, getString(R.string.bug_send)) { send(c.applicationContext, field.text.toString()) }
        fun allow() { send.isEnabled = field.text.isNotBlank(); send.alpha = if (send.isEnabled) 1f else 0.4f }
        field.doAfterTextChanged { allow() }
        allow()
        val list = page(c).apply {
            heading(R.string.bug_invite_title)
            for (t in listOf(R.string.bug_invite_what, R.string.bug_invite_how, R.string.bug_invite_repro)) addView(hint(c, t))
            addView(field)
            action(send)
            addView(hint(c, R.string.bug_send_hint))
            addView(hint(c, R.string.bug_privacy))
        }
        return ScrollView(c).apply { addView(list) }
    }

    override fun onResume() { super.onResume(); requireActivity().setTitle(R.string.screen_bug) }

    /** Reads the log in the background, then opens the mail app with everything in place. */
    private fun send(app: Context, description: String) {
        thread {
            val log = BugReport.log(app)
            ContextCompat.getMainExecutor(app).execute {
                if (log == null) Toast.makeText(app, R.string.bug_log_failed, Toast.LENGTH_LONG).show()
                runCatching { app.startActivity(Intent.createChooser(BugReport.mail(app, description, log), null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { Toast.makeText(app, R.string.bug_no_mail, Toast.LENGTH_LONG).show() }
            }
        }
    }
}

/** A thank-you from the author: a word, the link to leave a tip for his cat, and who made the keyboard. */
class TipFragment : Fragment() {
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val c = requireContext()
        val list = page(c).apply {
            heading(R.string.tip_title)
            addView(hint(c, R.string.tip_p1))
            action(MetroUi.button(c, "ko-fi.com/kenshi1299") {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://ko-fi.com/kenshi1299"))) }.onFailure { Toast.makeText(c, R.string.no_browser, Toast.LENGTH_SHORT).show() }
            })
            addView(hint(c, R.string.tip_p2))
            addView(hint(c, R.string.tip_p3))
            heading(R.string.tip_credits)
            addView(credit(c, R.drawable.tip_kenshi, "Kenshi", R.string.tip_kenshi))
            addView(credit(c, R.drawable.tip_maty, "Maty", R.string.tip_maty))
        }
        return ScrollView(c).apply { addView(list) }
    }

    override fun onResume() { super.onResume(); requireActivity().setTitle(R.string.screen_tip) }

    /** A person (or a cat) in the thanks: a photo of them, the name, and what they did. */
    private fun credit(c: Context, photo: Int, name: String, role: Int) = LinearLayout(c).apply {
        setPadding(0, c.dp(8f).toInt(), 0, c.dp(8f).toInt())
        addView(ImageView(c).apply { setImageResource(photo); contentDescription = null }, LinearLayout.LayoutParams(c.dp(104f).toInt(), c.dp(104f).toInt()))
        addView(LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; setPadding(c.dp(14f).toInt(), 0, 0, 0)
            addView(MetroUi.label(c, name, 22f, MetroUi.accent(c), Fonts.light(c)))
            addView(hint(c, role))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }
}
