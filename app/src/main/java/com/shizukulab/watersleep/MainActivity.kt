package com.shizukulab.watersleep

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.view.Gravity
import android.text.InputType
import android.view.View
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

/**
 * 水分・睡眠記録（Android単体版）
 *
 * - 起床スタートで1日を開始し、就寝ボタンで締める
 * - 時間帯（既定2時間）ごとに目安量（既定300ml）を表示
 * - 一口+20ml、量ボタン、カスタム量で記録
 * - データは SharedPreferences に JSON で保存（端末内のみ）
 */
class MainActivity : Activity() {

    // ---------- データモデル ----------

    data class Intake(val at: Long, var ml: Int)

    data class DayRecord(
        val date: String,            // 起床日 yyyy-MM-dd
        var wakeAt: Long,
        var bedAt: Long = 0L,        // 0 = 未記録（記録中）
        var sleepStartAt: Long = 0L, // 入眠の目安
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
    private var pendingBounce = false
    private var continueStaleDate: String? = null // 前日分を続けて記録する場合の日付
    private val days = mutableListOf<DayRecord>() // 新しい順

    // ---------- ライフサイクル ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        load()
        render()
    }

    override fun onDestroy() { bgmOn = false; bgmThread?.interrupt(); super.onDestroy() }

    override fun onResume() {
        super.onResume()
        render()
    }

    // ---------- 保存 / 読み込み ----------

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
            // 壊れたデータは無視して空から始める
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

    // ---------- 状態ヘルパー ----------

    /** 記録中（就寝未記録）の日。なければ null */
    private fun activeDay(): DayRecord? = days.firstOrNull { it.bedAt == 0L }

    private fun startDay() {
        val now = System.currentTimeMillis()
        days.add(
            0,
            DayRecord(
                date = dateFmt.format(Date(now)),
                wakeAt = now,
                goalMl = settings.dailyGoalMl
            )
        )
        save()
        render()
    }

    private fun addIntake(ml: Int) {
        val day = activeDay() ?: return
        if (ml <= 0) return
        val before = day.totalMl()
        day.intakes.add(Intake(System.currentTimeMillis(), ml))
        pendingBounce = true
        if (before < day.goalMl && day.totalMl() >= day.goalMl) playFanfare() else playPlop()
        save()
        render()
    }

    // ---------- 画面描画 ----------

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

        // ヘッダー
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(text("🍊 水分・睡眠記録", 24f, bold = true, color = C_ACCENT).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(Button(this).apply {
            text = if (bgmOn) "♪ ON" else "♪ OFF"
            styleOutline(this)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { toggleBgm() }
        })
        header.addView(Button(this).apply {
            text = "設定"
                styleOutline(this)
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { showSettingsDialog() }
        })
        root.addView(header)
        root.addView(
            text(
                "目標 ${settings.dailyGoalMl} ml/日 · ${settings.slotMinutes}分ごとに ${settings.slotGoalMl} ml · 入眠まで約${settings.sleepLatencyMinutes}分",
                13f, color = C_DIM
            )
        )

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

    /** 起床日が今日より前で、就寝が未記録のまま残っている */
    private fun isStale(day: DayRecord): Boolean =
        day.date < dateFmt.format(Date()) && day.date != continueStaleDate

    private fun renderStart(root: LinearLayout) {
        val last = days.firstOrNull()
        if (last != null && last.sleepStartAt > 0) {
            root.addView(
                text(
                    "昨夜は ${timeFmt.format(Date(last.bedAt))} に就寝、入眠の目安は ${timeFmt.format(Date(last.sleepStartAt))} でした。",
                    15f
                ).withTopMargin(16)
            )
            root.addView(Button(this).apply {
                text = "入眠時刻を調整する"
                styleOutline(this)
                setOnClickListener { adjustSleepStart(last) }
            })
        }
        root.addView(
            text("起きたらスタートを押してください。そこから就寝まで、時間帯ごとの目安に沿って水分を記録できます。", 15f)
                .withTopMargin(16)
        )
        root.addView(characterRow("おはよう！起きたらスタートしてね♪"))
        root.addView(bigButton("起床スタート") { startDay() })
    }

    private fun renderStale(root: LinearLayout, day: DayRecord) {
        root.addView(
            text(
                "${day.date} の起床の記録が、就寝ボタンを押さないまま残っています（合計 ${day.totalMl()} ml）。",
                15f
            ).withTopMargin(16)
        )
        root.addView(bigButton("就寝を記録せずに締めて起床スタート") {
            // 就寝時刻不明のまま締める（bedAt に起床時刻を入れ、入眠は未記録扱い）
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

        // 合計と進捗
        root.addView(
            text("${timeFmt.format(Date(day.wakeAt))} 起床 · 合計 $total / ${day.goalMl} ml", 18f, bold = true)
                .withTopMargin(16)
        )
        root.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = day.goalMl
            progress = total.coerceAtMost(day.goalMl)
            progressDrawable = LayerDrawable(
                arrayOf(
                    rounded(C_BORDER, 999),
                    ClipDrawable(rounded(Color.parseColor("#29B6F6"), 999), Gravity.START, ClipDrawable.HORIZONTAL)
                )
            ).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(12)
            ).apply { topMargin = dp(10) }
        })
        val remain = day.goalMl - total
        root.addView(
            text(
                if (remain > 0) "目標まであと $remain ml" else "目標達成です 🎉",
                14f, color = C_DIM
            )
        )

        root.addView(characterRow(when {
            remain <= 0 -> "目標達成！すごいね🎉"
            total == 0 -> "おはよう！ひと口どうぞ♪"
            total * 2 >= day.goalMl -> "いいペース！あと半分だよ"
            else -> "ひと口どうぞ♪ 無理しないでね"
        }))

        // 現在の時間帯の目安
        val slotStart = day.wakeAt + currentIdx * slotMs
        val slotEnd = slotStart + slotMs
        val slotDrunk = day.intakes.filter { it.at in slotStart until slotEnd }.sumOf { it.ml }
        val slotRemain = settings.slotGoalMl - slotDrunk
        root.addView(
            text(
                "いまの時間帯 ${timeFmt.format(Date(slotStart))}〜${timeFmt.format(Date(slotEnd))}：" +
                    "$slotDrunk / ${settings.slotGoalMl} ml" +
                    if (slotRemain > 0) "（あと $slotRemain ml が目安）" else "（目安達成）",
                15f
            ).withTopMargin(12)
        )

        // 記録ボタン
        root.addView(bigButton("一口　+20 ml") { addIntake(20) })
        root.addView(text("一口は約15〜20mlとして、20mlで記録します", 12f, color = C_DIM).apply {
            gravity = Gravity.CENTER
        })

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

        // カスタム量
        val customRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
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

        // 時間帯ごとの記録（タップで合計を修正）
        root.addView(text("時間帯ごとの記録", 17f, bold = true).withTopMargin(20))
        root.addView(text("時間帯をタップすると、その時間帯の合計量を修正できます", 12f, color = C_DIM))
        val slotCount = (currentIdx + 1).coerceAtMost(24)
        for (i in 0 until slotCount) {
            val start = day.wakeAt + i * slotMs
            val end = start + slotMs
            val drunk = day.intakes.filter { it.at in start until end }.sumOf { it.ml }
            val label = "${timeFmt.format(Date(start))}〜${timeFmt.format(Date(end))}" +
                (if (i == currentIdx) "　いま" else "") +
                "　$drunk / ${settings.slotGoalMl} ml"
            root.addView(Button(this).apply {
                text = label
                styleSlot(this, i == currentIdx)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { editSlotTotal(day, start, end, drunk) }
            })
        }

        // 今日の記録一覧
        if (day.intakes.isNotEmpty()) {
            root.addView(text("今日の記録", 17f, bold = true).withTopMargin(20))
            for (intake in day.intakes.asReversed()) {
                root.addView(
                    text("${timeFmt.format(Date(intake.at))}　${intake.ml} ml", 15f)
                )
            }
        }

        // 就寝
        root.addView(bigButton("就寝", C_BED) {
            val t = System.currentTimeMillis()
            day.bedAt = t
            day.sleepStartAt = t + settings.sleepLatencyMinutes * 60_000L
            save()
            render()
        })
        root.addView(
            text(
                "押した時刻から約${settings.sleepLatencyMinutes}分後を入眠の目安として記録します。実際の入眠時刻は翌日に調整できます。",
                12f, color = C_DIM
            ).apply { gravity = Gravity.CENTER }
        )
    }



    // ---------- SE（音源ファイルなし・合成） ----------
    private fun playTone(freqStart: Double, freqEnd: Double, durationMs: Int, volume: Double = 0.5) {
        Thread {
            try {
                val sampleRate = 44100
                val count = sampleRate * durationMs / 1000
                val buffer = ShortArray(count)
                var phase = 0.0
                for (i in 0 until count) {
                    val t = i.toDouble() / count
                    val freq = freqStart + (freqEnd - freqStart) * t
                    phase += 2 * Math.PI * freq / sampleRate
                    val env = (1 - t) * (1 - t)
                    buffer[i] = (Math.sin(phase) * env * volume * Short.MAX_VALUE).toInt().toShort()
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(buffer.size * 2)
                    .build()
                track.write(buffer, 0, buffer.size)
                track.play()
                Thread.sleep(durationMs.toLong() + 50)
                track.release()
            } catch (e: Exception) { }
        }.start()
    }

    private fun playPlop() {
        // 候補3：軽く弾けるピチピチ（エコー付き）
        for (e in 0 until 5) {
            android.os.Handler(mainLooper).postDelayed({
                playTone(1200.0, 900.0, 180, 0.6 * Math.pow(0.55, e.toDouble()))
            }, e * 90L)
        }
    }
    private fun playFanfare() {
        val notes = listOf(523.25, 659.25, 783.99, 1046.5)
        notes.forEachIndexed { i, f ->
            android.os.Handler(mainLooper).postDelayed({ playTone(f, f, 500, 0.28) }, i * 160L)
        }
        listOf(523.25, 659.25, 783.99, 1046.5, 1318.5).forEach { f ->
            android.os.Handler(mainLooper).postDelayed({ playTone(f, f, 1400, 0.16) }, 680L)
        }
    }

    // ---------- BGM（軽快ループ・合成） ----------
    private var bgmOn = false
    private var bgmThread: Thread? = null
    private fun toggleBgm() {
        bgmOn = !bgmOn
        if (bgmOn) startBgm() else bgmThread?.interrupt()
        render()
    }
    private fun startBgm() {
        bgmThread = Thread {
            val beatMs = 455L // 132 BPM
            val melody = listOf(72,76,79,76,81,79,76,72,74,77,81,77,79,79,76,76,72,76,79,84,81,79,76,74,72,72,0,0)
            val bass = listOf(48,55,53,55,50,57,55,55,48,55,53,55,50,57,55,55,48,55,53,55,50,57,55,55,48,55,53,55)
            try {
                while (bgmOn && !Thread.currentThread().isInterrupted) {
                    for (i in melody.indices) {
                        if (!bgmOn) break
                        val m = melody[i]
                        if (m > 0) playTone(440.0 * Math.pow(2.0, (m - 69) / 12.0), 440.0 * Math.pow(2.0, (m - 69) / 12.0), 430, 0.16)
                        val b = bass[i]
                        playTone(440.0 * Math.pow(2.0, (b - 69) / 12.0), 440.0 * Math.pow(2.0, (b - 69) / 12.0), 410, 0.08)
                        Thread.sleep(beatMs)
                    }
                }
            } catch (e: InterruptedException) { }
        }.apply { start() }
    }

    private fun characterRow(message: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        row.addView(ShizukuView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(104))
            if (pendingBounce) {
                pendingBounce = false
                post {
                    scaleX = 1.18f; scaleY = 0.82f
                    animate().scaleX(1f).scaleY(1f).setDuration(550)
                        .setInterpolator(android.view.animation.OvershootInterpolator(3.5f)).start()
                }
            }
        })
        row.addView(text(message, 16f, bold = true).apply {
            background = rounded(Color.WHITE, 16, C_BORDER)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) }
        })
        return row
    }

    /** しずくちゃん：水滴＋ナイトキャップ（横バーは帽子のつば） */
    class ShizukuView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat(); val h = height.toFloat()
            val cx = w / 2f
            // 水滴
            val drop = Path().apply {
                moveTo(cx, h * 0.30f)
                cubicTo(cx + w * 0.34f, h * 0.58f, cx + w * 0.36f, h * 0.72f, cx + w * 0.30f, h * 0.84f)
                cubicTo(cx + w * 0.20f, h * 0.98f, cx - w * 0.20f, h * 0.98f, cx - w * 0.30f, h * 0.84f)
                cubicTo(cx - w * 0.36f, h * 0.72f, cx - w * 0.34f, h * 0.58f, cx, h * 0.30f)
                close()
            }
            paint.style = Paint.Style.FILL; paint.color = Color.parseColor("#29B6F6")
            canvas.drawPath(drop, paint)
            // ナイトキャップ（三角＋つば＋ポンポン）
            val cap = Path().apply {
                moveTo(cx - w * 0.22f, h * 0.40f); lineTo(cx + w * 0.26f, h * 0.10f); lineTo(cx + w * 0.18f, h * 0.29f); close()
            }
            paint.color = Color.parseColor("#5B5BD6"); canvas.drawPath(cap, paint)
            paint.color = Color.parseColor("#8B8BF0")
            canvas.save()
            canvas.rotate(-16.6f, cx, h * 0.345f)
            canvas.drawRoundRect(RectF(cx - w * 0.24f, h * 0.32f, cx + w * 0.20f, h * 0.40f), h * 0.04f, h * 0.04f, paint)
            canvas.restore()
            paint.color = Color.parseColor("#FFD54F")
            canvas.drawCircle(cx + w * 0.28f, h * 0.10f, w * 0.07f, paint)
            // 顔
            paint.color = Color.parseColor("#12303F")
            canvas.drawCircle(cx - w * 0.13f, h * 0.68f, w * 0.035f, paint)
            canvas.drawCircle(cx + w * 0.13f, h * 0.68f, w * 0.035f, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = w * 0.03f; paint.strokeCap = Paint.Cap.ROUND
            canvas.drawArc(RectF(cx - w * 0.10f, h * 0.68f, cx + w * 0.10f, h * 0.84f), 20f, 140f, false, paint)
            paint.style = Paint.Style.FILL; paint.color = Color.parseColor("#FFCC99")
            canvas.drawCircle(cx - w * 0.22f, h * 0.76f, w * 0.055f, paint)
            canvas.drawCircle(cx + w * 0.22f, h * 0.76f, w * 0.055f, paint)
        }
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
                if (day.sleepStartAt > 0) {
                    sb.append(" · 入眠 ${timeFmt.format(Date(day.sleepStartAt))}")
                }
            } else {
                sb.append(" · 就寝 未記録")
            }
            root.addView(text(sb.toString(), 14f).apply {
                background = rounded(C_SURFACE, 12, C_BORDER)
                setPadding(dp(14), dp(14), dp(14), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            })
        }
    }

    // ---------- ダイアログ ----------

    /** 時間帯の合計量を修正する（差分を1件の記録として調整） */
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
                // その時間帯の記録を消して、合計1件に置き換える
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
        TimePickerDialog(
            this,
            { _, hour, minute ->
                val c = Calendar.getInstance().apply {
                    timeInMillis = day.bedAt
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, 0)
                }
                // 就寝より前になったら翌日扱い
                if (c.timeInMillis < day.bedAt) c.add(Calendar.DAY_OF_YEAR, 1)
                day.sleepStartAt = c.timeInMillis
                save()
                render()
            },
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            true
        ).show()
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
                settings.dailyGoalMl = goalInput.text.toString().toIntOrNull()?.coerceAtLeast(1)
                    ?: settings.dailyGoalMl
                settings.slotMinutes = slotMinInput.text.toString().toIntOrNull()?.coerceIn(10, 720)
                    ?: settings.slotMinutes
                settings.slotGoalMl = slotGoalInput.text.toString().toIntOrNull()?.coerceAtLeast(1)
                    ?: settings.slotGoalMl
                settings.sleepLatencyMinutes =
                    latencyInput.text.toString().toIntOrNull()?.coerceIn(0, 600)
                        ?: settings.sleepLatencyMinutes
                save()
                render()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // ---------- UIヘルパー（Web版CSSのパレットに合わせたライト固定テーマ） ----------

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
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) }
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
        b.background = rounded(Color.WHITE, 14, C_ACCENT)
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
        b.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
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
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(marginDp) }
    }

    private fun bigButton(label: String, fill: Int = C_ACCENT, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            stylePrimary(this, fill)
            textSize = 18f
            minHeight = dp(64)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
            setOnClickListener { onClick() }
        }

    companion object {
        // Web版CSS変数（ライト）: --bg / --surface / --text / --dim / --border / --accent 等
        private val C_BG = Color.parseColor("#FFF6E8")
        private val C_SURFACE = Color.parseColor("#FFFFFF")
        private val C_TEXT = Color.parseColor("#4A2A00")
        private val C_DIM = Color.parseColor("#9A6B3F")
        private val C_BORDER = Color.parseColor("#F5D9B8")
        private val C_ACCENT = Color.parseColor("#F26D00")
        private val C_ACCENT_SOFT = Color.parseColor("#FFFFFF")
        private val C_BED = Color.parseColor("#4456A8")
        private const val PREFS = "water_sleep"
        private const val KEY_DATA = "data_v1"
        private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.JAPAN)
        private val timeFmt = SimpleDateFormat("HH:mm", Locale.JAPAN)
    }
}
