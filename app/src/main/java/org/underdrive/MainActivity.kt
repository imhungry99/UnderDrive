package org.underdrive
import android.app.Activity
import android.app.PendingIntent
import android.content.*
import android.hardware.usb.*
import android.os.Bundle
import android.os.SystemClock
import android.widget.*

class MainActivity : Activity() {
    private lateinit var usb: UsbManager
    private lateinit var log: TextView
    private lateinit var devices: LinearLayout
    private var busy = false
    private val permission = "org.underdrive.USB_PERMISSION"
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { if (!busy) refresh() }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(USB_SERVICE) as UsbManager
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,48,24,24) }
        root.addView(TextView(this).apply { text = "UnderDrive 0.4"; textSize = 26f })
        root.addView(TextView(this).apply { text = "Diagnóstico experimental. Desconecte os motores e isole a rede CAN. Sem comandos de acionamento." })
        root.addView(Button(this).apply { text = "Buscar USB"; setOnClickListener { if (!busy) refresh() } })
        devices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; root.addView(devices)
        root.addView(Button(this).apply { text = "Copiar diagnóstico"; setOnClickListener { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("UnderDrive",log.text)) } })
        log = TextView(this).apply { setTextIsSelectable(true) }; root.addView(log)
        setContentView(ScrollView(this).apply { addView(root) })
        val filter = IntentFilter(permission).apply { addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) }
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(receiver,filter)
        refresh()
    }
    private fun refresh() {
        devices.removeAllViews()
        val report = StringBuilder()
        for (d in usb.deviceList.values) {
            report.append("VID=%04x PID=%04x permission=%s\n".format(d.vendorId,d.productId,usb.hasPermission(d)))
            for (i in 0 until d.interfaceCount) {
                val f = d.getInterface(i)
                report.append("Interface ${f.id}: class=${f.interfaceClass} subclass=${f.interfaceSubclass}\n")
                for (j in 0 until f.endpointCount) { val e=f.getEndpoint(j); report.append(" endpoint=${e.address} type=${e.type} max=${e.maxPacketSize}\n") }
            }
            devices.addView(Button(this).apply { text = "Autorizar USB %04x:%04x".format(d.vendorId,d.productId); isEnabled = !usb.hasPermission(d); setOnClickListener { usb.requestPermission(d,PendingIntent.getBroadcast(this@MainActivity,d.deviceId,Intent(permission).setPackage(packageName),PendingIntent.FLAG_IMMUTABLE)) } })
            devices.addView(Button(this).apply { text = "Capturar CAN por 5 s"; isEnabled = usb.hasPermission(d); setOnClickListener {
                if (!busy) { busy = true; isEnabled = false; log.text = "Capturando..."
                Thread { val result = runCatching { capture(d) }.getOrElse { "Erro: ${it.stackTraceToString()}" }; runOnUiThread { busy = false; if (!isDestroyed) { log.text = result; isEnabled = true } } }.start() }
            } })
        }
        log.text = if (report.isEmpty()) "Nenhum dispositivo USB detectado." else report.toString()
    }
    private fun capture(d: UsbDevice): String {
        val name = d.productName.orEmpty()
        require(name == "Flex Motor Controller" || name == "SPARK MAX Motor Controller") { "Nome USB não reconhecido: $name" }
        val interfaces = (0 until d.interfaceCount).map { d.getInterface(it) }
        val control = interfaces.first { it.interfaceClass == 2 }
        val data = interfaces.first { it.interfaceClass == 10 }
        val endpoints = (0 until data.endpointCount).map { data.getEndpoint(it) }
        val input = endpoints.first { it.type == 2 && it.direction == UsbConstants.USB_DIR_IN }
        val output = endpoints.first { it.type == 2 && it.direction == UsbConstants.USB_DIR_OUT }
        val conn = usb.openDevice(d) ?: error("USB indisponível")
        val raw = StringBuilder()
        var opened = false
        try {
            check(conn.claimInterface(control,true)); check(conn.claimInterface(data,true))
            val coding = byteArrayOf(0,0xc2.toByte(),1,0,0,0,8)
            check(conn.controlTransfer(0x21,0x20,0,control.id,coding,7,500)==7)
            check(conn.controlTransfer(0x21,0x22,3,control.id,null,0,500)>=0)
            fun send(s:String) { val b=s.toByteArray(Charsets.US_ASCII); check(conn.bulkTransfer(output,b,b.size,500)==b.size) }
            send("S8\r"); send("O\r"); opened=true
            val buffer=ByteArray(4096); val end=SystemClock.elapsedRealtime()+5000
            var bytes=0
            while(SystemClock.elapsedRealtime()<end) {
                val n=conn.bulkTransfer(input,buffer,buffer.size,200)
                if(n>0) { bytes+=n; if(raw.length<24000) raw.append(String(buffer,0,n,Charsets.US_ASCII).take(24000-raw.length)) }
            }
            val ids=raw.toString().split('\r','\n').mapNotNull { line ->
                if(line.length>=10 && line.startsWith("T")) line.substring(1,9).toIntOrNull(16) else null
            }.filter { ((it ushr 24) and 31)==2 && ((it ushr 16) and 255)==21 }.map { it and 63 }.distinct().sorted()
            return "USB: $name\nBytes: $bytes\nCAN IDs observados: $ids\n\n$raw"
        } finally {
            if(opened) runCatching { val b="C\r".toByteArray(); conn.bulkTransfer(output,b,b.size,500) }
            conn.releaseInterface(data); conn.releaseInterface(control); conn.close()
        }
    }
    override fun onDestroy() { unregisterReceiver(receiver); super.onDestroy() }
}
