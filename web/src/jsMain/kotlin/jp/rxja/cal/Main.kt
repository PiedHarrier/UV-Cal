package jp.rxja.cal

import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import org.w3c.dom.*
import org.w3c.dom.url.URL
import org.w3c.files.Blob
import org.w3c.files.FileReader
import kotlin.math.roundToInt

private val scope = MainScope()
private var original: ByteArray? = null
private var edit: ByteArray? = null
private var backedUp = false
private var busy = false
private var current = 0
private val inputs = mutableListOf<HTMLInputElement>()

private inline fun <reified T : HTMLElement> add(tag: String, parent: HTMLElement = document.body!!): T {
    val e = document.createElement(tag) as T
    parent.appendChild(e)
    return e
}

private fun button(label: String, parent: HTMLElement = document.body!!, onClick: () -> Unit) =
    add<HTMLButtonElement>("button", parent).apply {
        textContent = label
        onclick = { onClick() }
    }

fun main() {
    val status = add<HTMLParagraphElement>("p")
    status.textContent = "本体を通常モードで起動し、USBで接続して「読み出し」を押してください"
    lateinit var enable: () -> Unit
    lateinit var show: () -> Unit

    fun withRadio(job: suspend (Radio) -> String) {
        if (busy) return
        busy = true
        enable()
        status.textContent = "通信中… ケーブルを抜かないでください"
        scope.launch {
            status.textContent = try {
                val link = WebSerialLink.open()
                try {
                    val radio = Radio(link)
                    radio.connect()
                    job(radio)
                } finally {
                    link.shutdown()
                }
            } catch (e: Throwable) {
                "失敗: ${e.message}"
            }
            busy = false
            enable()
            show()
        }
    }

    fun commit(): Boolean {
        val data = edit ?: return true
        for ((i, input) in inputs.withIndex()) {
            val f = Calibration.sections[current].fields[i]
            val v = input.value.trim().toIntOrNull()
            if (v != null && v == f.get(data)) continue
            if (v == null || v < f.min || v > f.max) {
                window.alert("${f.label} が範囲外です")
                return false
            }
            f.set(data, v)
        }
        return true
    }

    val read = button("読み出し") {
        withRadio { r ->
            val data = Calibration.readVerified(r)
            original = data
            edit = data.copyOf()
            backedUp = false
            "読み出し完了 (${r.version})。まずバックアップを保存してください"
        }
    }
    val save = button("バックアップ保存") {
        val data = original ?: return@button
        val a = document.createElement("a") as HTMLAnchorElement
        a.href = URL.createObjectURL(Blob(arrayOf<Any>(data.unsafeCast<Int8Array>())))
        a.download = "calibration-${kotlin.js.Date.now().toLong()}.dat"
        a.click()
        backedUp = window.confirm("バックアップファイルが保存されたことを確認できましたか？")
        enable()
    }
    add<HTMLSpanElement>("span").textContent = " 復元: "
    val load = add<HTMLInputElement>("input")
    load.type = "file"
    load.onchange = {
        load.files?.item(0)?.let { file ->
            val fr = FileReader()
            fr.onload = {
                val backup = Int8Array(fr.result.unsafeCast<ArrayBuffer>()).unsafeCast<ByteArray>()
                val data = edit
                if (backup.size != Radio.SIZE) {
                    status.textContent = "ファイルエラー: 512バイトではありません"
                } else if (data != null) {
                    Calibration.restore(data, backup)
                    show()
                    status.textContent = "復元内容を反映しました。「変更を書き込む」で本体に書き込みます"
                }
                Unit
            }
            fr.readAsArrayBuffer(file)
        }
        load.value = ""
        Unit
    }
    val write = button("変更を書き込む") {
        if (!commit()) return@button
        val before = original?.copyOf() ?: return@button
        val after = edit?.copyOf() ?: return@button
        val count = Calibration.changedBlocks(before, after).size
        if (count == 0) {
            window.alert("変更はありません")
        } else if (window.confirm("$count ブロックを書き込みます。読み出した本体と同じものを選んでください")) {
            withRadio { r ->
                val check = Calibration.writeVerified(r, before, after)
                original = check
                edit = check.copyOf()
                "書き込みと照合が完了しました。本体の電源を入れ直してください"
            }
        }
    }
    lateinit var report: HTMLPreElement
    val all = button("全データを見る") { original?.let { report.textContent = Calibration.report(it) } }

    val select = add<HTMLSelectElement>("select", add<HTMLDivElement>("div"))
    for (s in Calibration.sections) add<HTMLOptionElement>("option", select).textContent = s.name
    val form = add<HTMLDivElement>("div")
    report = add("pre")

    select.onchange = {
        if (commit()) {
            current = select.selectedIndex
            show()
        } else {
            select.selectedIndex = current
        }
        Unit
    }

    show = show@{
        form.textContent = ""
        inputs.clear()
        val source = original ?: return@show
        val data = edit ?: return@show
        for (f in Calibration.sections[current].fields) {
            val label = add<HTMLLabelElement>("label", form)
            label.textContent = "${f.label}（読み出し時: ${f.get(source)}、範囲 ${f.min}〜${f.max}） "
            val input = add<HTMLInputElement>("input", label)
            input.type = "number"
            input.value = f.get(data).toString()
            inputs.add(input)
        }
        if (current == 1) {
            fun decimal(hint: String) = add<HTMLInputElement>("input", form).apply { placeholder = hint }
            val shown = decimal("本体の表示電圧 (V)")
            val real = decimal("テスターの実測電圧 (V)")
            button("補正値を計算", form) {
                val s = shown.value.toDoubleOrNull()
                val r = real.value.toDoubleOrNull()
                if (s == null || r == null || s !in 5.0..10.0 || r !in 5.0..10.0) {
                    window.alert("電圧は5〜10Vで入力してください")
                } else {
                    val old = Calibration.sections[1].fields[0].get(source)
                    inputs[0].value = (old * s / r).roundToInt().toString()
                }
            }
        }
    }

    enable = {
        read.disabled = busy
        save.disabled = busy || original == null
        load.disabled = busy || !backedUp
        write.disabled = busy || !backedUp
        all.disabled = busy || original == null
        select.disabled = busy
    }
    enable()
}
