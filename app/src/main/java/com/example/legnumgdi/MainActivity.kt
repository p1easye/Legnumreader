package com.example.legnumgdi // Замените на имя вашего пакета

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.android.app.Activity()
import androidx.lifecycle.lifecycleScope
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.*
import java.io.IOException

class MainActivity : android.app.Activity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvData: TextView
    private var serialPort: UsbSerialPort? = null
    private var pollingJob: Job? = null

    private val ACTION_USB_PERMISSION = "com.example.legnumgdi.USB_PERMISSION"

    // Таблица параметров для 4G93 1.8 GDI (1997)
    private enum class GdiPid(val id: Byte, val title: String, val unit: String, val formula: (Int) -> Double) {
        RPM(0x21, "Обороты (RPM)", "об/мин", { it * 31.25 }),
        COOLANT_TEMP(0x10, "Темп. ОЖ", "°C", { it - 40.0 }),
        AIR_TEMP(0x3A, "Темп. воздуха", "°C", { it - 40.0 }),
        FUEL_PRESSURE(0x14, "Давление ТНВД", "МПа", { it * 0.0195 }), // Норма GDI: 4.5 - 5.2 МПа
        TPS(0x17, "Дроссель (TPS)", "%", { it * 100.0 / 255.0 }),
        INJECTOR_PW(0x29, "Впрыск форсунок", "мс", { it * 0.256 }),
        IGNITION_ADV(0x06, "УОЗ", "град", { it - 20.0 }),
        KNOCK_SUM(0x26, "Детонация (Knock)", "ед", { it.toDouble() }),
        MAF_HZ(0x1A, "ДМРВ (MAF)", "Гц", { it * 6.29 }),
        FUEL_TRIM_LOW(0x0C, "Коррекция (Low)", "%", { (it - 128) * 0.1953 }),
        FUEL_TRIM_MID(0x0D, "Коррекция (Mid)", "%", { (it - 128) * 0.1953 }),
        O2_SENSOR(0x13, "Лямбда (O2)", "В", { it * 0.0195 }),
        TARGET_IDLE(0x24, "Целевой ХХ", "об/мин", { it * 7.8125 })
    }

    // Расшифровка кодов неисправностей Mitsubishi 4G93 GDI (MUT-II)
    private val gdiDtcMap = mapOf(
        11 to "Датчик кислорода (Лямбда-зонд)",
        12 to "Датчик массового расхода воздуха (ДМРВ)",
        13 to "Датчик температуры воздуха на впуске",
        14 to "Датчик положения дроссельной заслонки (TPS)",
        15 to "Датчик положения моторчика ХХ (ISC)",
        21 to "Датчик температуры охлаждающей жидкости (ДТОЖ)",
        22 to "Датчик положения коленвала (ДПКВ)",
        23 to "Датчик положения распредвала (ДПРВ)",
        24 to "Датчик скорости автомобиля",
        25 to "Датчик барометрического давления",
        31 to "Датчик детонации",
        36 to "Цепь контроля угла опережения зажигания",
        41 to "Форсунки / Усилитель форсунок (GDI Driver)",
        44 to "Катушки зажигания (цилиндры 1-4 / 2-3)",
        52 to "Датчик положения педали акселератора (APS)",
        54 to "Система иммобилайзера",
        56 to "Неисправность системы давления топлива (ТНВД GDI)",
        64 to "Цепь контроля генератора (FR)",
        71 to "Электронный дроссель / Сервопривод",
        92 to "Система обратной связи дроссельной заслонки"
    )

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION == intent.action) {
                synchronized(this) {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                        connectToFtdi(device)
                    } else {
                        tvStatus.text = "Статус: Доступ к USB отклонен"
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvData = findViewById(R.id.tvData)

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        findViewById<Button>(R.id.btnConnect).setOnClickListener { findAndRequestUsb() }
        findViewById<Button>(R.id.btnReadDtc).setOnClickListener { readDtcCodes() }
        findViewById<Button>(R.id.btnClearDtc).setOnClickListener { clearDtcCodes() }
    }

    private fun findAndRequestUsb() {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        // Ищем конкретно FTDI FT232RL
        val ftdiProber = UsbSerialProber(UsbSerialProber.getDefaultProbeTable().apply {
            addProduct(0x0403, 0x6001, FtdiSerialDriver::class.java)
        })
        val drivers = ftdiProber.findAllDrivers(manager)

        if (drivers.isEmpty()) {
            tvStatus.text = "Статус: Кабель FT232RL не найден"
            return
        }

        val device = drivers.device
        if (!manager.hasPermission(device)) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val permissionIntent = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
            manager.requestPermission(device, permissionIntent)
        } else {
            connectToFtdi(device)
        }
    }

    private fun connectToFtdi(device: UsbDevice) {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val driver = FtdiSerialDriver(device)
        val connection = manager.openDevice(driver.device) ?: return

        try {
            serialPort = driver.ports.apply {
                open(connection)
                // FT232RL точно выставляет 15625 бод
                setParameters(15625, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                dtr = true
                rts = true
            }
            startMutSession()
        } catch (e: Exception) {
            tvStatus.text = "Ошибка открытия порта FTDI: ${e.message}"
        }
    }

    private fun startMutSession(skipInit: Boolean = false) {
        pollingJob?.cancel()
        pollingJob = lifecycleScope.launch(Dispatchers.IO) {
            if (!skipInit) {
                withContext(Dispatchers.Main) { tvStatus.text = "Статус: 5-baud инициализация FT232RL..." }
                val initSuccess = performFiveBaudInit()
                if (!initSuccess) {
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "Статус: ЭБУ не ответил (проверьте зажигание и 1-й пин)"
                    }
                    return@launch
                }
            }

            withContext(Dispatchers.Main) { tvStatus.text = "Статус: Онлайн | 4G93 1.8 GDI" }

            while (isActive) {
                val sb = StringBuilder()
                for (pid in GdiPid.values()) {
                    val rawValue = requestMutByte(pid.id)
                    if (rawValue != null) {
                        val calculated = pid.formula(rawValue)
                        sb.append(String.format("%-20s: %.2f %s\n", pid.title, calculated, pid.unit))
                    } else {
                        sb.append(String.format("%-20s: --\n", pid.title))
                    }
                    delay(12)
                }

                withContext(Dispatchers.Main) {
                    tvData.text = sb.toString()
                }
                delay(120)
            }
        }
    }

    private suspend fun performFiveBaudInit(): Boolean {
        val port = serialPort ?: return false
        return try {
            val dummy = ByteArray(64)
            port.read(dummy, 50)

            // FT232RL аппаратно удерживает линию Tx в 0 ровно 1800 мс (адрес 0x00 на 5 бод)
            port.setBreak(true)
            delay(1800)
            port.setBreak(false)
            delay(200)

            val response = ByteArray(10)
            val bytesRead = port.read(response, 1000)
            bytesRead > 0 && response.any { it == 0x55.toByte() }
        } catch (e: Exception) {
            false
        }
    }

    private fun requestMutByte(pid: Byte): Int? {
        val port = serialPort ?: return null
        return try {
            port.write(byteArrayOf(pid), 100)

            val buffer = ByteArray(2)
            var totalRead = 0
            val startTime = System.currentTimeMillis()

            while (totalRead < 2 && (System.currentTimeMillis() - startTime) < 150) {
                val chunk = ByteArray(2 - totalRead)
                val read = port.read(chunk, 50)
                if (read > 0) {
                    System.arraycopy(chunk, 0, buffer, totalRead, read)
                    totalRead += read
                }
            }

            if (totalRead == 2 && buffer == pid) {
                buffer.toInt() and 0xFF
            } else {
                null
            }
        } catch (e: IOException) {
            null
        }
    }

    private fun readDtcCodes() {
        lifecycleScope.launch(Dispatchers.IO) {
            pollingJob?.cancel()
            delay(100)

            // В MUT-II активные ошибки лежат в регистрах 0x11 / 0x12 (или 0x00 / 0x01)
            val byte1 = requestMutByte(0x11) ?: 0
            val byte2 = requestMutByte(0x12) ?: 0
            val foundCodes = decodeMutDtc(byte1, byte2)
val resultText = buildString {
append("=== КОДЫ НЕИСПРАВНОСТЕЙ ===\n\n")
if (foundCodes.isEmpty()) {
append("Активных ошибок не обнаружено (00).\n")
} else {
for (code in foundCodes) {
val desc = gdiDtcMap[code] ?: "Неизвестный код Mitsubishi"
append("• Код $code: $desc\n")
}
}
append("\n(Сырые байты: 0x11=${byte1}, 0x12=${byte2})\n")
append("\nВозврат к датчикам через 4 сек...")
}
withContext(Dispatchers.Main) { tvData.text = resultText }
delay(4000)
startMutSession(skipInit = true)
}
}
// Декодирование битовой маски ошибок MUT-II
private fun decodeMutDtc(b1: Int, b2: Int): List {
val codes = mutableListOf()
// Таблица соответствия битов для ЭБУ 4G93
val bitMapByte1 = listOf(11, 12, 13, 14, 15, 21, 22, 23)
val bitMapByte2 = listOf(24, 25, 31, 36, 41, 44, 56, 64)
for (i in 0..7) {
if ((b1 and (1 shl i)) != 0) codes.add(bitMapByte1[i])
if ((b2 and (1 shl i)) != 0) codes.add(bitMapByte2[i])
}
return codes
}
private fun clearDtcCodes() {
lifecycleScope.launch(Dispatchers.IO) {
pollingJob?.cancel()
delay(100)
val res = requestMutByte(0xFC.toByte())
withContext(Dispatchers.Main) {
tvData.text = if (res != null) {
"Команда сброса ошибок (0xFC) выполнена!\nВозврат к датчикам через 3 сек..."
} else {
"Ошибка при сбросе кодов.\nВозврат к датчикам через 3 сек..."
}
}
delay(3000)
startMutSession(skipInit = true)
}
}
override fun onDestroy() {
super.onDestroy()
pollingJob?.cancel()
try { unregisterReceiver(usbReceiver) } catch (: Exception) {}
try { serialPort?.close() } catch (: Exception) {}
}
}
