package io.github.guilhermetonin.youauto

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.media.session.MediaController
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

// GPS speed for the car's audio-only cover (see YoutubeScreen.listenSpeed); only the phone can show the prompt.
// A grant (from requestLocation) tells a running car screen to start the GPS it could not start before.
internal fun Activity.locationAnswered() {
    if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        prefs(this).edit().putLong("locationGrantedAt", System.currentTimeMillis()).apply()
}

internal fun Activity.requestLocation() {
    if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED)
        requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION), 1)
}

// Voice search from the phone's assistant ("Ok Google, play X on YouAuto", spec voice-lint): the text the media session
// searches, "" for a request with none (the session then resumes the video).
internal fun voiceQuery(query: String?) = query?.trim().orEmpty()

/**
 * Share target: a YouTube link shared from any app (the YouTube app's Share > YouAuto) plays in the car, or waits
 * for the car screen like a video tapped in the phone remote. Also the voice search entry (MEDIA_PLAY_FROM_SEARCH):
 * the query goes to the media session, which plays the first result in the car or keeps it for the car screen
 * (searchToPlay). No UI of its own: a toast, then gone.
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            val query = voiceQuery(intent.getStringExtra(android.app.SearchManager.QUERY))
            MediaController(this, mediaSession(this).sessionToken).transportControls.playFromSearch(query, intent.extras)
            // A blank request only resumes a video already in the car: nothing is kept for later. The search runs after
            // this (searchToPlay) and may end on the results page, so the toast says searching, not playing.
            val msg = if (carPlaying()) R.string.voice_sent else if (query.isNotEmpty()) R.string.voice_saved else null
            msg?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            return finish()
        }
        val id = sharedVideoId(intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.dataString)
        val msg = when {
            id == null -> R.string.share_no_video
            carPlaying() -> R.string.video_sent
            else -> R.string.video_saved
        }
        if (id != null) MediaController(this, mediaSession(this).sessionToken).transportControls.playFromMediaId(id, null)
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }
}

/**
 * Lightweight native phone settings screen sharing the exact same SharedPreferences keys as the car's
 * SettingsScreen. Uses framework widgets directly (no deprecated PreferenceFragment, no extra dependencies).
 */
class SettingsActivity : Activity() {
    private var navSwitch: Switch? = null
    private var updatingNavSwitch = false

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) =
        locationAnswered()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTitle(R.string.settings)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        setContentView(buildContent())
    }

    override fun onResume() {
        super.onResume()
        val sw = navSwitch ?: return
        updatingNavSwitch = true
        sw.isChecked = navSwitchShown(flag(this, "navOverlay"), navAccess())
        updatingNavSwitch = false
    }

    override fun onNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun attrColor(attr: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) getColor(tv.resourceId) else tv.data
        } else {
            0xFF888888.toInt()
        }
    }

    private fun selectableBackground(): Int =
        obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).run {
            getResourceId(0, 0).also { recycle() }
        }

    private fun buildContent(): View {
        val iconTint = obtainStyledAttributes(intArrayOf(android.R.attr.colorControlNormal)).run {
            getColorStateList(0).also { recycle() }
        }
        val textPrimary = attrColor(android.R.attr.textColorPrimary)
        val textSecondary = attrColor(android.R.attr.textColorSecondary)
        val accentColor = attrColor(android.R.attr.colorAccent)
        val dividerColor = (textSecondary and 0x00FFFFFF) or 0x26000000
        val rippleRes = selectableBackground()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(24))
        }

        fun addHeader(titleRes: Int, first: Boolean) {
            if (!first) {
                container.addView(View(this).apply {
                    setBackgroundColor(dividerColor)
                }, LinearLayout.LayoutParams(-1, dp(1)).apply {
                    topMargin = dp(8)
                    bottomMargin = dp(4)
                })
            }
            container.addView(TextView(this).apply {
                setText(titleRes)
                setTextColor(accentColor)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setPaddingRelative(dp(16), dp(16), dp(16), dp(8))
            })
        }

        fun buildRow(
            iconRes: Int?,
            titleRes: Int,
            summaryText: String?,
            trailing: View?,
            onClick: (() -> Unit)?,
        ): View {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPaddingRelative(dp(16), dp(12), dp(16), dp(12))
                if (rippleRes != 0) setBackgroundResource(rippleRes)
                if (onClick != null) setOnClickListener { onClick() }
            }
            if (iconRes != null) {
                row.addView(ImageView(this).apply {
                    setImageResource(iconRes)
                    imageTintList = iconTint
                }, LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                    marginEnd = dp(20)
                })
            } else {
                row.addView(View(this), LinearLayout.LayoutParams(dp(44), dp(1)))
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            textCol.addView(TextView(this).apply {
                setText(titleRes)
                setTextColor(textPrimary)
                textSize = 16f
            })
            val summaryView = TextView(this).apply {
                text = summaryText.orEmpty()
                setTextColor(textSecondary)
                textSize = 14f
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                visibility = if (summaryText.isNullOrEmpty()) View.GONE else View.VISIBLE
                setPadding(0, dp(2), 0, 0)
            }
            textCol.addView(summaryView)
            row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
            if (trailing != null) {
                row.addView(trailing, LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(12)
                })
            }
            row.tag = summaryView
            return row
        }

        PHONE_GROUPS.forEachIndexed { idx, (groupTitle, keys) ->
            addHeader(groupTitle, first = idx == 0)
            keys.forEach { key ->
                val iconRes = SETTING_ICONS.getValue(key)
                val c = CHOICES.find { it.key == key }
                if (c != null) {
                    lateinit var summaryView: TextView
                    val row = buildRow(
                        iconRes = iconRes,
                        titleRes = c.title,
                        summaryText = label(c, choice(this, c)),
                        trailing = null,
                    ) {
                        val optionKeys = c.options.keys.toList()
                        val optionLabels = c.options.values.map { getString(it) }.toTypedArray()
                        val currentIndex = optionKeys.indexOf(choice(this, c)).coerceAtLeast(0)
                        AlertDialog.Builder(this)
                            .setTitle(c.title)
                            .setSingleChoiceItems(optionLabels, currentIndex) { dialog, which ->
                                setChoice(this, c, optionKeys[which])
                                summaryView.text = optionLabels[which]
                                dialog.dismiss()
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    summaryView = row.tag as TextView
                    container.addView(row)
                } else {
                    val f = FLAGS.first { it.key == key }
                    val sw = Switch(this).apply {
                        isChecked = if (f.key == "navOverlay") navSwitchShown(flag(this@SettingsActivity, f.key), navAccess())
                        else flag(this@SettingsActivity, f.key)
                        contentDescription = getString(f.title)
                        setOnCheckedChangeListener { _, checked ->
                            if (f.key == "navOverlay" && updatingNavSwitch) return@setOnCheckedChangeListener
                            setFlag(this@SettingsActivity, f.key, checked)
                            if (f.key == "audioWhileMoving" && checked) {
                                requestLocation()
                            }
                            if (f.key == "navOverlay" && checked && !navAccess()) {
                                startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                            }
                        }
                    }
                    if (f.key == "navOverlay") navSwitch = sw
                    val row = buildRow(
                        iconRes = iconRes,
                        titleRes = f.title,
                        summaryText = getString(SWITCH_SUMMARIES.getValue(key)),
                        trailing = sw,
                    ) {
                        sw.toggle()
                    }
                    container.addView(row)
                }
            }
            if (groupTitle == R.string.group_car) {
                container.addView(buildRow(
                    iconRes = R.drawable.ic_navigation,
                    titleRes = R.string.nav_preview_title,
                    summaryText = getString(R.string.nav_preview_summary),
                    trailing = null,
                ) {
                    val car = currentCarLink()
                    if (car != null && car.hasPlayer) {
                        car.previewNavCard()
                        Toast.makeText(this, R.string.nav_preview_sent, Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, R.string.nav_preview_no_car, Toast.LENGTH_LONG).show()
                    }
                })
            }
        }

        // Privacy & session section
        addHeader(R.string.group_privacy, first = false)
        container.addView(buildRow(
            iconRes = R.drawable.ic_close,
            titleRes = R.string.clear_session_title,
            summaryText = getString(R.string.clear_session_summary),
            trailing = null,
        ) {
            AlertDialog.Builder(this)
                .setTitle(R.string.clear_session_title)
                .setMessage(R.string.clear_session_confirm)
                .setPositiveButton(R.string.clear_session_action) { _, _ ->
                    SessionManager.clearSession(this) { ok ->
                        val msg = if (ok) R.string.clear_session_done else R.string.clear_session_failed
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })

        // About & Privacy credits section
        addHeader(R.string.group_about, first = false)
        container.addView(buildRow(
            iconRes = R.mipmap.ic_launcher,
            titleRes = R.string.about_title,
            summaryText = getString(R.string.about_summary, BuildConfig.VERSION_NAME),
            trailing = null,
        ) {
            AlertDialog.Builder(this)
                .setIcon(R.mipmap.ic_launcher)
                .setTitle(R.string.about_title)
                .setMessage(R.string.about_message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        })

        return ScrollView(this).apply {
            isFillViewport = true
            addView(container)
        }
    }
}
