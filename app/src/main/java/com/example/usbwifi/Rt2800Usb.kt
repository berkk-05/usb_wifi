package com.example.usbwifi

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection

/**
 * RT2800 ailesi (RT3572) için düşük seviye USB erişimi.
 * Linux drivers/net/wireless/ralink/rt2x00 (rt2x00usb.c, rt2800usb.c, rt2800lib.c)
 * kodlarının birebir Kotlin karşılığı.
 */
class Rt2800Usb(private val conn: UsbDeviceConnection, private val log: (String) -> Unit) {

    companion object {
        // USB vendor request kodları (rt2x00usb.h)
        const val USB_DEVICE_MODE = 1
        const val USB_MULTI_WRITE = 6
        const val USB_MULTI_READ = 7
        const val USB_EEPROM_READ = 9

        // USB_DEVICE_MODE değerleri
        const val USB_MODE_FIRMWARE = 8
        const val USB_MODE_AUTORUN = 17

        const val REQ_IN = UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR   // 0xC0
        const val REQ_OUT = UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR // 0x40

        const val REGISTER_TIMEOUT = 100
        const val REGISTER_TIMEOUT_FIRMWARE = 1000
        const val REGISTER_BUSY_COUNT = 100
        const val CSR_CACHE_SIZE = 64

        // Register adresleri (rt2800.h / rt2800usb.h)
        const val WPDMA_GLO_CFG = 0x0208
        const val PBF_SYS_CTRL = 0x0400
        const val HOST_CMD_CSR = 0x0404
        const val EFUSE_CTRL = 0x0580
        const val EFUSE_DATA0 = 0x0590
        const val EFUSE_DATA1 = 0x0594
        const val EFUSE_DATA2 = 0x0598
        const val EFUSE_DATA3 = 0x059c
        const val MAC_CSR0 = 0x1000
        const val AUTOWAKEUP_CFG = 0x1208
        const val FIRMWARE_IMAGE_BASE = 0x3000
        const val H2M_MAILBOX_CSR = 0x7010
        const val H2M_MAILBOX_CID = 0x7014
        const val H2M_MAILBOX_STATUS = 0x701c
        const val H2M_INT_SRC = 0x7024
        const val H2M_BBP_AGENT = 0x7028

        const val MCU_BOOT_SIGNAL = 0x72
        const val EEPROM_SIZE = 0x200
    }

    class HwException(msg: String) : Exception(msg)

    // ---------------- Temel register erişimi ----------------

    // Linux gibi: yoğun trafikte kontrol aktarımları gecikebilir, birkaç kez dene
    fun readReg(offset: Int): Int {
        val buf = ByteArray(4)
        var n = -1
        for (attempt in 0 until 3) {
            n = conn.controlTransfer(REQ_IN, USB_MULTI_READ, 0, offset, buf, 4, REGISTER_TIMEOUT)
            if (n == 4) return le32(buf, 0)
        }
        throw HwException(loc("readReg(0x%04x) başarısız: %d", "readReg(0x%04x) failed: %d").format(offset, n))
    }

    fun writeReg(offset: Int, value: Int) {
        val buf = byteArrayOf(
            value.toByte(), (value ushr 8).toByte(),
            (value ushr 16).toByte(), (value ushr 24).toByte())
        var n = -1
        for (attempt in 0 until 3) {
            n = conn.controlTransfer(REQ_OUT, USB_MULTI_WRITE, 0, offset, buf, 4, REGISTER_TIMEOUT)
            if (n == 4) return
        }
        throw HwException(loc("writeReg(0x%04x) başarısız: %d", "writeReg(0x%04x) failed: %d").format(offset, n))
    }

    /** rt2x00usb_register_multiwrite: 64 baytlık parçalar halinde yazar. */
    fun multiWrite(offset: Int, data: ByteArray, start: Int, length: Int) {
        var off = offset
        var pos = start
        var left = length
        while (left > 0) {
            val size = minOf(CSR_CACHE_SIZE, left)
            val chunk = data.copyOfRange(pos, pos + size)
            val n = conn.controlTransfer(REQ_OUT, USB_MULTI_WRITE, 0, off, chunk, size, REGISTER_TIMEOUT)
            if (n != size) throw HwException(loc("multiWrite(0x%04x) başarısız: %d", "multiWrite(0x%04x) failed: %d").format(off, n))
            off += size; pos += size; left -= size
        }
    }

    /** rt2x00usb_vendor_request_sw: veri olmadan tek komut. */
    fun vendorRequestSw(request: Int, offset: Int, value: Int, timeout: Int) {
        val n = conn.controlTransfer(REQ_OUT, request, value, offset, null, 0, timeout)
        if (n < 0) throw HwException(loc("vendorRequestSw(req=$request, value=$value) başarısız: $n", "vendorRequestSw(req=$request, value=$value) failed: $n"))
    }

    /** Bir register alanının (mask) sıfırlanmasını bekler (rt2800_regbusy_read). */
    fun waitClear(offset: Int, mask: Int): Int {
        repeat(REGISTER_BUSY_COUNT) {
            val reg = readReg(offset)
            if ((reg and mask) == 0) return reg
            Thread.sleep(1)
        }
        throw HwException(loc("0x%04x register'ı meşgul kaldı (mask 0x%08x)", "register 0x%04x stayed busy (mask 0x%08x)").format(offset, mask))
    }

    // ---------------- Firmware ----------------

    fun waitCsrReady() {
        repeat(REGISTER_BUSY_COUNT) {
            val reg = readReg(MAC_CSR0)
            if (reg != 0 && reg != -1) return
            Thread.sleep(1)
        }
        throw HwException(loc("Donanım kararsız (MAC_CSR0 hazır değil)", "Hardware unstable (MAC_CSR0 not ready)"))
    }

    /** rt2800usb_autorun_detect: true ise çip firmware'ini kendi yüklemiş demektir. */
    fun autorunDetect(): Boolean {
        val buf = ByteArray(4)
        val n = conn.controlTransfer(REQ_IN, USB_DEVICE_MODE, USB_MODE_AUTORUN, 0, buf, 4,
            REGISTER_TIMEOUT_FIRMWARE)
        // Çip burada 4 yerine 1 bayt dönebiliyor; Linux da uzunluğu kontrol etmiyor.
        // Gerekli bilgi (en düşük 2 bit) ilk baytta.
        if (n < 1) throw HwException(loc("autorunDetect başarısız: $n", "autorunDetect failed: $n"))
        return (buf[0].toInt() and 0x3) == 2
    }

    fun disableWpdma() {
        var reg = readReg(WPDMA_GLO_CFG)
        reg = reg and 0x0000000f.inv()   // TX/RX DMA enable + busy bitleri = 0
        reg = reg or 0x00000040          // TX_WRITEBACK_DONE = 1
        writeReg(WPDMA_GLO_CFG, reg)
    }

    fun mcuRequest(command: Int, token: Int, arg0: Int, arg1: Int) {
        waitClear(H2M_MAILBOX_CSR, 0xff000000.toInt())   // OWNER alanı boşalana kadar
        val reg = (1 shl 24) or ((token and 0xff) shl 16) or ((arg1 and 0xff) shl 8) or (arg0 and 0xff)
        writeReg(H2M_MAILBOX_CSR, reg)
        writeReg(HOST_CMD_CSR, command and 0xff)
    }

    /** Firmware dosyasının (8 KB, iki adet 4 KB parça) CRC'sini doğrular. */
    fun checkFirmware(fw: ByteArray): String? {
        if (fw.size != 8192) return loc("Firmware boyutu ${fw.size}, 8192 olmalı", "Firmware size ${fw.size}, should be 8192")
        for (part in 0 until 2) {
            val base = part * 4096
            val fwCrc = ((fw[base + 4094].toInt() and 0xff) shl 8) or (fw[base + 4095].toInt() and 0xff)
            var crc = 0xffff
            for (i in base until base + 4094) {
                crc = crc xor (fw[i].toInt() and 0xff)
                repeat(8) { crc = if ((crc and 1) != 0) (crc ushr 1) xor 0x8408 else crc ushr 1 }
            }
            crc = ((crc and 0xff) shl 8) or ((crc ushr 8) and 0xff)  // swab16
            if (crc != fwCrc) return loc("Parça $part CRC hatalı (0x%04x != 0x%04x)", "Part $part CRC mismatch (0x%04x != 0x%04x)").format(crc, fwCrc)
        }
        return null
    }

    /** rt2800_load_firmware + rt2800usb_write_firmware (RT3572: 2. 4 KB parça). */
    fun loadFirmware(fw: ByteArray) {
        writeReg(AUTOWAKEUP_CFG, 0)
        waitCsrReady()
        disableWpdma()

        if (autorunDetect()) {
            log(loc("Çip AutoRun modunda, firmware yazmaya gerek yok.", "Chip is in AutoRun mode, no need to write firmware."))
        } else {
            log(loc("Firmware yazılıyor (4096 bayt → 0x3000)...", "Writing firmware (4096 bytes → 0x3000)..."))
            multiWrite(FIRMWARE_IMAGE_BASE, fw, 4096, 4096)
        }
        writeReg(H2M_MAILBOX_CID, -1)
        writeReg(H2M_MAILBOX_STATUS, -1)
        vendorRequestSw(USB_DEVICE_MODE, 0, USB_MODE_FIRMWARE, REGISTER_TIMEOUT_FIRMWARE)
        Thread.sleep(10)
        writeReg(H2M_MAILBOX_CSR, 0)

        var ready = false
        for (i in 0 until REGISTER_BUSY_COUNT) {
            if ((readReg(PBF_SYS_CTRL) and 0x80) != 0) { ready = true; break }
            Thread.sleep(1)
        }
        if (!ready) throw HwException(loc("PBF_SYS_CTRL hazır olmadı — firmware başlamadı", "PBF_SYS_CTRL not ready — firmware did not start"))
        log(loc("PBF_SYS_CTRL hazır ✔", "PBF_SYS_CTRL ready ✔"))

        disableWpdma()
        writeReg(H2M_BBP_AGENT, 0)
        writeReg(H2M_MAILBOX_CSR, 0)
        writeReg(H2M_INT_SRC, 0)
        mcuRequest(MCU_BOOT_SIGNAL, 0, 0, 0)
        Thread.sleep(1)
    }

    // ---------------- EEPROM / eFuse ----------------

    /** 256 adet 16-bit kelimelik EEPROM içeriğini döndürür. */
    fun readEeprom(): IntArray {
        val useEfuse = autorunDetect() || ((readReg(EFUSE_CTRL) and 0x80000000.toInt()) != 0)
        val words = IntArray(EEPROM_SIZE / 2)
        if (useEfuse) {
            log(loc("EEPROM kaynağı: eFuse", "EEPROM source: eFuse"))
            var i = 0
            while (i < words.size) {
                var reg = readReg(EFUSE_CTRL)
                reg = (reg and 0x03fe0000.inv()) or ((i shl 17) and 0x03fe0000) // ADDRESS_IN
                reg = reg and 0x000000c0.inv()                                     // MODE = 0
                reg = reg or 0x40000000                                            // KICK
                writeReg(EFUSE_CTRL, reg)
                waitClear(EFUSE_CTRL, 0x40000000)
                // Linux'taki gibi: DATA3 → i, DATA2 → i+2, DATA1 → i+4, DATA0 → i+6
                val regs = intArrayOf(EFUSE_DATA3, EFUSE_DATA2, EFUSE_DATA1, EFUSE_DATA0)
                for (k in 0 until 4) {
                    val v = readReg(regs[k])
                    words[i + k * 2] = v and 0xffff
                    words[i + k * 2 + 1] = (v ushr 16) and 0xffff
                }
                i += 8
            }
        } else {
            log(loc("EEPROM kaynağı: harici EEPROM", "EEPROM source: external EEPROM"))
            val buf = ByteArray(EEPROM_SIZE)
            val n = conn.controlTransfer(REQ_IN, USB_EEPROM_READ, 0, 0, buf, EEPROM_SIZE, 2000)
            if (n != EEPROM_SIZE) throw HwException(loc("EEPROM okuma başarısız: $n", "EEPROM read failed: $n"))
            for (w in words.indices) {
                words[w] = (buf[w * 2].toInt() and 0xff) or ((buf[w * 2 + 1].toInt() and 0xff) shl 8)
            }
        }
        return words
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
}
