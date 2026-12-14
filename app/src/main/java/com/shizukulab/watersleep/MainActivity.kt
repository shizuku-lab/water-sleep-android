package com.shizukulab.watersleep

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.view.Gravity
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    data class Intake(val at: Long, var ml: Int)

    data class DayRecord(
        val date: String,
        var wakeAt: Long,
        var bedAt: Long = 0L,
        var sleepStartAt: Long = 0L,
        var goalMl: Int,
        val intakes: MutableList<Intake> = mutableListOf()
    ) {
        fun totalMl(): Int = intakes.sumOf { it.ml }
    }

    data class Settings(
        var dailyGoalMl: Int = 2500,
        var slotMinutes: Int = 120,
        var slotGoalMl: Int = 300,
        var sleepLatencyMinutes: Int = 60
    )

    private var settings = Settings()
    private var continueStaleDate: String? = null
    private val days = mutableListOf<DayRecord>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        load()
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun load() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_DATA, null) ?: return
        try {
            val root = JSONObject(raw)
            val s = root.optJSONObject("settings")
            if (s != null) {
                settings = Settings(
                    dailyGoalMl = s.optInt("dailyGoalMl", 2500),
                    slotMinutes = s.optInt("slotMinutes", 120),
                    slotGoalMl = s.optInt("slotGoalMl", 300),
                    sleepLatencyMinutes = s.optInt("sleepLatencyMinutes", 60)
                )
            }
            days.clear()
            val arr = root.optJSONArray("days") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val d = arr.getJSONObject(i)
                val day = DayRecord(
                    date = d.getString("date"),
                    wakeAt = d.getLong("wakeAt"),
                    bedAt = d.optLong("bedAt", 0L),
                    sleepStartAt = d.optLong("sleepStartAt", 0L),
                    goalMl = d.optInt("goalMl", settings.dailyGoalMl)
                )
                val intakes = d.optJSONArray("intakes") ?: JSONArray()
                for (j in 0 until intakes.length()) {
                    val it = intakes.getJSONObject(j)
                    day.intakes.add(Intake(it.getLong("at"), it.getInt("ml")))
                }
                days.add(day)
            }
            days.sortByDescending { it.wakeAt }
        } catch (e: Exception) {
        }
    }

    private fun save() {
        val root = JSONObject()
        root.put(
            "settings", JSONObject()
                .put("dailyGoalMl", settings.dailyGoalMl)
                .put("slotMinutes", settings.slotMinutes)
                .put("slotGoalMl", settings.slotGoalMl)
                .put("sleepLatencyMinutes", settings.sleepLatencyMinutes)
        )
        val arr = JSONArray()
        for (day in days) {
            val d = JSONObject()
                .put("date", day.date)
                .put("wakeAt", day.wakeAt)
                .put("bedAt", day.bedAt)
                .put("sleepStartAt", day.sleepStartAt)
                .put("goalMl", day.goalMl)
            val intakes = JSONArray()
            for (intake in day.intakes) {
                intakes.put(JSONObject().put("at", intake.at).put("ml", intake.ml))
            }
            d.put("intakes", intakes)
            arr.put(d)
        }
        root.put("days", arr)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DATA, root.toString()).apply()
    }

    private fun activeDay(): DayRecord? = days.firstOrNull { it.bedAt == 0L }

    private fun startDay() {
        val now = System.currentTimeMillis()
        days.add(0, DayRecord(date = dateFmt.format(Date(now)), wakeAt = now, goalMl = settings.dailyGoalMl))
        save()
        render()
    }

    private fun addIntake(ml: Int) {
        val day = activeDay() ?: return
        if (ml <= 0) return
        day.intakes.add(Intake(System.currentTimeMillis(), ml))
        save()
        render()
    }

    private fun render() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(48))
            setBackgroundColor(C_BG)
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(C_BG)
            addView(root)
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(text("水分・睡眠記録", 22f, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(Button(this).apply {
            text = "設定"
            styleOutline(this)
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { showSettingsDialog() }
        })
        root.addView(header)
        root.addView(text("目標 ${settings.dailyGoalMl} ml/日 · ${settings.slotMinutes}分ごとに ${settings.slotGoalMl} ml · 入眠まで約${settings.sleepLatencyMinutes}分", 13f, color = C_DIM))
        val active = activeDay()
        val mainCard = card()
        root.addView(mainCard)
        when {
            active == null -> renderStart(mainCard)
            isStale(active) -> renderStale(mainCard, active)
            else -> renderActive(mainCard, active)
        }
        renderHistory(root)
        setContentView(scroll)
    }

    private fun isStale(day: DayRecord): Boolean =
        day.date < dateFmt.format(Date()) && day.date != continueStaleDate

    private fun renderStart(root: LinearLayout) {
        val last = days.firstOrNull()
        if (last != null && last.sleepStartAt > 0) {
            root.addView(text("昨夜は ${timeFmt.format(Date(last.bedAt))} に就寝、入眠の目安は ${timeFmt.format(Date(last.sleepStartAt))} でした。", 15f).withTopMargin(16))
            root.addView(Button(this).apply {
                text = "入眠時刻を調整する"
                styleOutline(this)
                setOnClickListener { adjustSleepStart(last) }
            })
        }
        root.addView(text("起きたらスタートを押してください。そこから就寝まで、時間帯ごとの目安に沿って水分を記録できます。", 15f).withTopMargin(16))
        root.addView(bigButton("起床スタート") { startDay() })
    }

    private fun renderStale(root: LinearLayout, day: DayRecord) {
        root.addView(text("${day.date} の起床の記録が、就寝ボタンを押さないまま残っています（合計 ${day.totalMl()} ml）。", 15f).withTopMargin(16))
        root.addView(bigButton("就寝を記録せずに締めて起床スタート") {
            day.bedAt = day.wakeAt
            day.sleepStartAt = 0L
            save()
            startDay()
        })
        root.addView(Button(this).apply {
            text = "このまま記録を続ける"
            styleOutline(this)
            setOnClickListener { continueStaleDate = day.date; render() }
        })
    }

    private fun renderActive(root: LinearLayout, day: DayRecord) {
        val now = System.currentTimeMillis()
        val slotMs = settings.slotMinutes * 60_000L
        val currentIdx = ((now - day.wakeAt) / slotMs).toInt().coerceAtLeast(0)
        val total = day.totalMl()
        root.addView(text("${timeFmt.format(Date(day.wakeAt))} 起床 · 合計 $total / ${day.goalMl} ml", 18f, bold = true).withTopMargin(16))
        root.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = day.goalMl
            progress = total.coerceAtMost(day.goalMl)
            progressDrawable = LayerDrawable(
                arrayOf(
                    rounded(C_BORDER, 999),
                    ClipDrawable(rounded(C_ACCENT, 999), Gravity.START, ClipDrawable.HORIZONTAL)
                )
            ).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)).apply { topMargin = dp(10) }
        })
        val remain = day.goalMl - total
        root.addView(text(if (remain > 0) "目標まであと $remain ml" else "目標達成です 🎉", 14f, color = C_DIM))
        val slotStart = day.wakeAt + currentIdx * slotMs
        val slotEnd = slotStart + slotMs
        val slotDrunk = day.intakes.filter { it.at in slotStart until slotEnd }.sumOf { it.ml }
        val slotRemain = settings.slotGoalMl - slotDrunk
        root.addView(text("いまの時間帯 ${timeFmt.format(Date(slotStart))}〜${timeFmt.format(Date(slotEnd))}：$slotDrunk / ${settings.slotGoalMl} ml" + if (slotRemain > 0) "（あと $slotRemain ml が目安）" else "（目安達成）", 15f).withTopMargin(12))
        root.addView(bigButton("一口　+20 ml") { addIntake(20) })
        root.addView(text("一口は約15〜20mlとして、20mlで記録します", 12f, color = C_DIM).apply { gravity = Gravity.CENTER })
        val amounts = listOf(50, 100, 150, 200, 250)
        var row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        amounts.forEachIndexed { i, ml ->
            if (i == 3) {
                root.addView(row)
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            }
            row.addView(Button(this).apply {
                text = "$ml ml"
                styleAmount(this)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                    topMargin = dp(8)
                }
                setOnClickListener { addIntake(ml) }
            })
        }
        root.addView(row)
        val customRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        val customInput = EditText(this).apply {
            hint = "その他の量"
            styleInput(this)
            inputType = InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        customRow.addView(customInput)
        customRow.addView(text(" ml ", 15f))
        customRow.addView(Button(this).apply {
            text = "追加"
            stylePrimary(this)
            minHeight = dp(48)
            setPadding(dp(20), 0, dp(20), 0)
            setOnClickListener {
                val ml = customInput.text.toString().toIntOrNull()
                if (ml == null || ml <= 0) {
                    Toast.makeText(this@MainActivity, "量を入力してください", Toast.LENGTH_SHORT).show()
                } else {
                    addIntake(ml)
                }
            }
        })
        root.addView(customRow)
        if (day.intakes.isNotEmpty()) {
            root.addView(Button(this).apply {
                text = "直前の記録を取り消す（${day.intakes.last().ml} ml）"
                styleOutline(this)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
                setOnClickListener {
                    day.intakes.removeAt(day.intakes.lastIndex)
                    save()
                    render()
                }
            })
        }
        root.addView(text("時間帯ごとの記録", 17f, bold = true).withTopMargin(20))
        root.addView(text("時間帯をタップすると、その時間帯の合計量を修正できます", 12f, color = C_DIM))
        val slotCount = (currentIdx + 1).coerceAtMost(24)
        for (i in 0 until slotCount) {
            val start = day.wakeAt + i * slotMs
            val end = start + slotMs
            val drunk = day.intakes.filter { it.at in start until end }.sumOf { it.ml }
            val label = "${timeFmt.format(Date(start))}〜${timeFmt.format(Date(end))}" + (if (i == currentIdx) "　いま" else "") + "　$drunk / ${settings.slotGoalMl} ml"
            root.addView(Button(this).apply {
                text = label
                styleSlot(this, i == currentIdx)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { editSlotTotal(day, start, end, drunk) }
            })
        }
        if (day.intakes.isNotEmpty()) {
            root.addView(text("今日の記録", 17f, bold = true).withTopMargin(20))
            for (intake in day.intakes.asReversed()) {
                root.addView(text("${timeFmt.format(Date(intake.at))}　${intake.ml} ml", 15f))
            }
        }
        root.addView(bigButton("就寝", C_BED) {
            val t = System.currentTimeMillis()
            day.bedAt = t
            day.sleepStartAt = t + settings.sleepLatencyMinutes * 60_000L
            save()
            render()
        })
        root.addView(text("押した時刻から約${settings.sleepLatencyMinutes}分後を入眠の目安として記録します。実際の入眠時刻は翌日に調整できます。", 12f, color = C_DIM).apply { gravity = Gravity.CENTER })
    }

    private fun renderHistory(root: LinearLayout) {
        val past = days.filter { it.bedAt != 0L }
        if (past.isEmpty()) return
        root.addView(text("履歴", 17f, bold = true).withTopMargin(24))
        for (day in past) {
            val sb = StringBuilder()
            sb.append("${day.date}　合計 ${day.totalMl()} / ${day.goalMl} ml")
            sb.append("\n${timeFmt.format(Date(day.wakeAt))} 起床")
            if (day.bedAt > day.wakeAt) {
                sb.append(" · ${timeFmt.format(Date(day.bedAt))} 就寝")
                if (day.sleepStartAt > 0) sb.append(" · 入眠 ${timeFmt.format(Date(day.sleepStartAt))}")
            } else {
                sb.append(" · 就寝 未記録")
            }
            root.addView(text(sb.toString(), 14f).apply {
                background = rounded(C_SURFACE, 12, C_BORDER)
                setPadding(dp(14), dp(14), dp(14), dp(14))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            })
        }
    }

    private fun editSlotTotal(day: DayRecord, start: Long, end: Long, currentTotal: Int) {
        val input = EditText(this).apply {
            styleInput(this)
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(currentTotal.toString())
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("${timeFmt.format(Date(start))}〜${timeFmt.format(Date(end))} の合計量（ml）")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val target = input.text.toString().toIntOrNull() ?: return@setPositiveButton
                if (target < 0) return@setPositiveButton
                day.intakes.removeAll { it.at in start until end }
                if (target > 0) {
                    val at = minOf(System.currentTimeMillis(), end - 1).coerceAtLeast(start)
                    day.intakes.add(Intake(at, target))
                    day.intakes.sortBy { it.at }
                }
                save()
                render()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun adjustSleepStart(day: DayRecord) {
        val cal = Calendar.getInstance().apply {
            timeInMillis = if (day.sleepStartAt > 0) day.sleepStartAt else System.currentTimeMillis()
        }
        TimePickerDialog(this, { _, hour, minute ->
            val c = Calendar.getInstance().apply {
                timeInMillis = day.bedAt
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
            }
            if (c.timeInMillis < day.bedAt) c.add(Calendar.DAY_OF_YEAR, 1)
            day.sleepStartAt = c.timeInMillis
            save()
            render()
        }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
    }

    private fun showSettingsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun field(label: String, value: Int): EditText {
            layout.addView(text(label, 14f))
            val input = EditText(this).apply {
                styleInput(this)
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(value.toString())
            }
            layout.addView(input)
            return input
        }
        val goalInput = field("1日の目標量（ml）", settings.dailyGoalMl)
        val slotMinInput = field("時間帯の長さ（分）", settings.slotMinutes)
        val slotGoalInput = field("時間帯ごとの目安量（ml）", settings.slotGoalMl)
        val latencyInput = field("就寝から入眠までの目安（分）", settings.sleepLatencyMinutes)
        AlertDialog.Builder(this)
            .setTitle("設定")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                settings.dailyGoalMl = goalInput.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: settings.dailyGoalMl
                settings.slotMinutes = slotMinInput.text.toString().toIntOrNull()?.coerceIn(10, 720) ?: settings.slotMinutes
                settings.slotGoalMl = slotGoalInput.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: settings.slotGoalMl
                settings.sleepLatencyMinutes = latencyInput.text.toString().toIntOrNull()?.coerceIn(0, 600) ?: settings.sleepLatencyMinutes
                save()
                render()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun rounded(fill: Int, radiusDp: Int, strokeColor: Int? = null, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != null) setStroke(dp(strokeDp), strokeColor)
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(C_SURFACE, 16, C_BORDER)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) }
        elevation = dp(1).toFloat()
    }

    private fun stylePrimary(b: Button, fill: Int = C_ACCENT) {
        b.background = rounded(fill, 14)
        b.setTextColor(Color.WHITE)
        b.textSize = 17f
        b.setTypeface(b.typeface, android.graphics.Typeface.BOLD)
        b.isAllCaps = false
        b.minHeight = dp(56)
        b.stateListAnimator = null
    }

    private fun styleOutline(b: Button) {
        b.background = rounded(C_SURFACE, 999, C_ACCENT)
        b.setTextColor(C_ACCENT)
        b.textSize = 14f
        b.setTypeface(b.typeface, android.graphics.Typeface.BOLD)
        b.isAllCaps = false
        b.minHeight = dp(40)
        b.stateListAnimator = null
    }

    private fun styleAmount(b: Button) {
        b.background = rounded(C_ACCENT_SOFT, 12)
        b.setTextColor(C_ACCENT)
        b.textSize = 15f
        b.setTypeface(b.typeface, android.graphics.Typeface.BOLD)
        b.isAllCaps = false
        b.minHeight = dp(56)
        b.stateListAnimator = null
    }

    private fun styleSlot(b: Button, current: Boolean) {
        b.background = rounded(C_SURFACE, 12, if (current) C_ACCENT else C_BORDER, if (current) 2 else 1)
        b.setTextColor(C_TEXT)
        b.textSize = 14f
        b.isAllCaps = false
        b.minHeight = dp(52)
        b.stateListAnimator = null
        b.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
    }

    private fun styleInput(e: EditText) {
        e.background = rounded(C_SURFACE, 10, C_BORDER)
        e.setTextColor(C_TEXT)
        e.setHintTextColor(C_DIM)
        e.textSize = 16f
        e.minHeight = dp(48)
        e.setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, sizeSp: Float, bold: Boolean = false, color: Int = C_TEXT): TextView =
        TextView(this).apply {
            text = s
            textSize = sizeSp
            setLineSpacing(0f, 1.15f)
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    private fun TextView.withTopMargin(marginDp: Int): TextView = apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(marginDp) }
    }

    private fun bigButton(label: String, fill: Int = C_ACCENT, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            stylePrimary(this, fill)
            textSize = 18f
            minHeight = dp(64)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) }
            setOnClickListener { onClick() }
        }

    companion object {
        private val C_BG = Color.parseColor("#F4F8F9")
        private val C_SURFACE = Color.parseColor("#FFFFFF")
        private val C_TEXT = Color.parseColor("#16323A")
        private val C_DIM = Color.parseColor("#5B7280")
        private val C_BORDER = Color.parseColor("#DCE8EB")
        private val C_ACCENT = Color.parseColor("#0E7490")
        private val C_ACCENT_SOFT = Color.parseColor("#E0F0F4")
        private val C_BED = Color.parseColor("#4F5FB0")
        private const val PREFS = "water_sleep"
        private const val KEY_DATA = "data_v1"
        private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.JAPAN)
        private val timeFmt = SimpleDateFormat("HH:mm", Locale.JAPAN)
    }
}
