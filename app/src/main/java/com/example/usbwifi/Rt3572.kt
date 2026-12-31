package com.example.usbwifi

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint

/**
 * RT3572 + RF3052 radyo sürücüsü (yalnızca alma/tarama için).
 * Linux drivers/net/wireless/ralink/rt2x00/rt2800lib.c ve rt2800usb.c'deki
 * RT3572/USB yollarının Kotlin karşılığı. Register sabitleri Rt2800Regs.kt'de.
 */
class Rt3572(
    private val hw: Rt2800Usb,
    private val conn: UsbDeviceConnection,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
    private val ee: IntArray,
    private val log: (String) -> Unit
) {
    companion object {
        // EEPROM kelime adresleri (rt2800_eeprom_map)
        const val EE_MAC_ADDR_0 = 0x0002
        const val EE_NIC_CONF0 = 0x001a
        const val EE_NIC_CONF1 = 0x001b
        const val EE_FREQ = 0x001d
        const val EE_LED_AG_CONF = 0x001e
        const val EE_LED_ACT_CONF = 0x001f
        const val EE_LED_POLARITY = 0x0020
        const val EE_LNA = 0x0022
        const val EE_RSSI_BG = 0x0023
        const val EE_RSSI_BG2 = 0x0024
        const val EE_TXMIXER_GAIN_BG = 0x0024
        const val EE_RSSI_A = 0x0025
        const val EE_RSSI_A2 = 0x0026
        const val EE_TXMIXER_GAIN_A = 0x0026
        const val EE_TXPOWER_BG1 = 0x0029
        const val EE_TXPOWER_BG2 = 0x0030
        const val EE_TXPOWER_A1 = 0x003c
        const val EE_TXPOWER_A2 = 0x0053
        const val EE_BBP_START = 0x0078
        const val EE_BBP_SIZE = 16

        const val USB_MODE_RESET = 1

        /** rf_vals_3x: kanal, rf1, rf2, rf3 */
        val RF_VALS_3X = arrayOf(
            intArrayOf(1, 241, 2, 2), intArrayOf(2, 241, 2, 7), intArrayOf(3, 242, 2, 2),
            intArrayOf(4, 242, 2, 7), intArrayOf(5, 243, 2, 2), intArrayOf(6, 243, 2, 7),
            intArrayOf(7, 244, 2, 2), intArrayOf(8, 244, 2, 7), intArrayOf(9, 245, 2, 2),
            intArrayOf(10, 245, 2, 7), intArrayOf(11, 246, 2, 2), intArrayOf(12, 246, 2, 7),
            intArrayOf(13, 247, 2, 2), intArrayOf(14, 248, 2, 4),
            intArrayOf(36, 0x56, 0, 4), intArrayOf(38, 0x56, 0, 6), intArrayOf(40, 0x56, 0, 8),
            intArrayOf(44, 0x57, 0, 0), intArrayOf(46, 0x57, 0, 2), intArrayOf(48, 0x57, 0, 4),
            intArrayOf(52, 0x57, 0, 8), intArrayOf(54, 0x57, 0, 10), intArrayOf(56, 0x58, 0, 0),
            intArrayOf(60, 0x58, 0, 4), intArrayOf(62, 0x58, 0, 6), intArrayOf(64, 0x58, 0, 8),
            intArrayOf(100, 0x5b, 0, 8), intArrayOf(102, 0x5b, 0, 10), intArrayOf(104, 0x5c, 0, 0),
            intArrayOf(108, 0x5c, 0, 4), intArrayOf(110, 0x5c, 0, 6), intArrayOf(112, 0x5c, 0, 8),
            intArrayOf(116, 0x5d, 0, 0), intArrayOf(118, 0x5d, 0, 2), intArrayOf(120, 0x5d, 0, 4),
            intArrayOf(124, 0x5d, 0, 8), intArrayOf(126, 0x5d, 0, 10), intArrayOf(128, 0x5e, 0, 0),
            intArrayOf(132, 0x5e, 0, 4), intArrayOf(134, 0x5e, 0, 6), intArrayOf(136, 0x5e, 0, 8),
            intArrayOf(140, 0x5f, 0, 0),
            intArrayOf(149, 0x5f, 0, 9), intArrayOf(151, 0x5f, 0, 11), intArrayOf(153, 0x60, 0, 1),
            intArrayOf(157, 0x60, 0, 5), intArrayOf(159, 0x60, 0, 7), intArrayOf(161, 0x60, 0, 9),
            intArrayOf(165, 0x61, 0, 1), intArrayOf(167, 0x61, 0, 3), intArrayOf(169, 0x61, 0, 5),
            intArrayOf(171, 0x61, 0, 7), intArrayOf(173, 0x61, 0, 9)
        )
    }

    // ---- EEPROM'dan türetilen ayarlar (rt2800_init_eeprom / validate_eeprom) ----
    private val txChainHw: Int
    private val rxChainHw: Int
    /** Tasarruf modunda tek anten zinciri kullanılır (RF kısmının yarısı kapanır). */
    @Volatile var lowPower = false
        private set
    private val txChainNum: Int get() = if (lowPower) 1 else txChainHw
    private val rxChainNum: Int get() = if (lowPower) 1 else rxChainHw
    private val extLnaBg: Boolean
    private val extLnaA: Boolean
    private val btCoexist: Boolean
    private val freqOffset: Int
    private val txmixerGain24g: Int
    private val txmixerGain5g: Int
    val mac: ByteArray

    // Kalibrasyon sonuçları (drv_data)
    private var calibrationBw20 = 0
    private var calibrationBw40 = 0
    private var bbp25 = 0
    private var bbp26 = 0

    var lnaGain = 0
        private set
    var currentChannel = 0
        private set

    init {
        // NIC_CONF0 boşsa varsayılanlar
        if (ee[EE_NIC_CONF0] == 0xffff) {
            ee[EE_NIC_CONF0] = 2 or (1 shl 4) or (0x0001 shl 8)
        }
        if (ee[EE_NIC_CONF1] == 0xffff) ee[EE_NIC_CONF1] = 0
        if ((ee[EE_FREQ] and 0x00ff) == 0x00ff) ee[EE_FREQ] = ee[EE_FREQ] and 0xff00
        if ((ee[EE_FREQ] and 0xff00) == 0xff00) {
            ee[EE_LED_AG_CONF] = 0x5555
            ee[EE_LED_ACT_CONF] = 0x2221
            ee[EE_LED_POLARITY] = 0xa9f8
        }
        val defaultLnaGain = gf(ee[EE_LNA], EEPROM_LNA_A0)
        // RSSI ofsetleri (Linux: abs(u16 alan) > 10 ise 0)
        var w = ee[EE_RSSI_BG]
        if (gf(w, EEPROM_RSSI_BG_OFFSET0) > 10) w = sf(w, EEPROM_RSSI_BG_OFFSET0, 0)
        if (gf(w, EEPROM_RSSI_BG_OFFSET1) > 10) w = sf(w, EEPROM_RSSI_BG_OFFSET1, 0)
        ee[EE_RSSI_BG] = w
        txmixerGain24g = if ((ee[EE_TXMIXER_GAIN_BG] and 0xff) != 0xff)
            gf(ee[EE_TXMIXER_GAIN_BG], EEPROM_TXMIXER_GAIN_BG_VAL) else 0
        w = ee[EE_RSSI_BG2]
        if (gf(w, EEPROM_RSSI_BG2_OFFSET2) > 10) w = sf(w, EEPROM_RSSI_BG2_OFFSET2, 0)
        if (gf(w, EEPROM_RSSI_BG2_LNA_A1) == 0 || gf(w, EEPROM_RSSI_BG2_LNA_A1) == 0xff)
            w = sf(w, EEPROM_RSSI_BG2_LNA_A1, defaultLnaGain)
        ee[EE_RSSI_BG2] = w
        txmixerGain5g = if ((ee[EE_TXMIXER_GAIN_A] and 0xff) != 0xff)
            gf(ee[EE_TXMIXER_GAIN_A], EEPROM_TXMIXER_GAIN_A_VAL) else 0
        w = ee[EE_RSSI_A]
        if (gf(w, EEPROM_RSSI_A_OFFSET0) > 10) w = sf(w, EEPROM_RSSI_A_OFFSET0, 0)
        if (gf(w, EEPROM_RSSI_A_OFFSET1) > 10) w = sf(w, EEPROM_RSSI_A_OFFSET1, 0)
        ee[EE_RSSI_A] = w
        w = ee[EE_RSSI_A2]
        if (gf(w, EEPROM_RSSI_A2_OFFSET2) > 10) w = sf(w, EEPROM_RSSI_A2_OFFSET2, 0)
        if (gf(w, EEPROM_RSSI_A2_LNA_A2) == 0 || gf(w, EEPROM_RSSI_A2_LNA_A2) == 0xff)
            w = sf(w, EEPROM_RSSI_A2_LNA_A2, defaultLnaGain)
        ee[EE_RSSI_A2] = w

        txChainHw = gf(ee[EE_NIC_CONF0], EEPROM_NIC_CONF0_TXPATH)
        rxChainHw = gf(ee[EE_NIC_CONF0], EEPROM_NIC_CONF0_RXPATH)
        val conf1 = ee[EE_NIC_CONF1]
        extLnaA = gf(conf1, EEPROM_NIC_CONF1_EXTERNAL_LNA_5G) != 0
        extLnaBg = gf(conf1, EEPROM_NIC_CONF1_EXTERNAL_LNA_2G) != 0
        btCoexist = gf(conf1, EEPROM_NIC_CONF1_BT_COEXIST) != 0
        freqOffset = gf(ee[EE_FREQ], EEPROM_FREQ_OFFSET)

        mac = ByteArray(6)
        for (i in 0 until 3) {
            mac[i * 2] = (ee[EE_MAC_ADDR_0 + i] and 0xff).toByte()
            mac[i * 2 + 1] = ((ee[EE_MAC_ADDR_0 + i] ushr 8) and 0xff).toByte()
        }
        log(loc("Anten: TX=$txChainNum RX=$rxChainNum, harici LNA 2G=$extLnaBg 5G=$extLnaA, ", "Antenna: TX=$txChainNum RX=$rxChainNum, external LNA 2G=$extLnaBg 5G=$extLnaA, ") +
            "BT=$btCoexist, freqOffset=$freqOffset, txmixer=$txmixerGain24g/$txmixerGain5g")
        if (btCoexist) log(loc("⚠️ BT coexist bayrağı açık — bu yol test edilmedi", "⚠️ BT coexist flag set — this path is untested"))
    }

    // ---------------- Yardımcılar ----------------

    private fun sf(reg: Int, mask: Int, value: Int): Int {
        val shift = Integer.numberOfTrailingZeros(mask)
        return (reg and mask.inv()) or ((value shl shift) and mask)
    }
    private fun sf(reg: Int, mask: Int, value: Boolean): Int = sf(reg, mask, if (value) 1 else 0)
    private fun gf(reg: Int, mask: Int): Int = (reg and mask) ushr Integer.numberOfTrailingZeros(mask)

    private fun rr(offset: Int): Int = hw.readReg(offset)
    private fun wr(offset: Int, value: Int) = hw.writeReg(offset, value)

    private fun eeByte(wordAddr: Int, index: Int): Int {
        val byteOff = wordAddr * 2 + index
        val word = ee[byteOff / 2]
        val b = if (byteOff % 2 == 0) word and 0xff else (word ushr 8) and 0xff
        return b.toByte().toInt()  // s8
    }

    // ---------------- BBP / RFCSR erişimi ----------------

    private fun waitBusy(offset: Int, mask: Int, what: String): Int {
        repeat(Rt2800Usb.REGISTER_BUSY_COUNT) {
            val reg = rr(offset)
            if ((reg and mask) == 0) return reg
        }
        throw Rt2800Usb.HwException(loc("$what meşgul kaldı", "$what stayed busy"))
    }

    fun bbpW(word: Int, value: Int) {
        waitBusy(BBP_CSR_CFG, BBP_CSR_CFG_BUSY, "BBP")
        var reg = 0
        reg = sf(reg, BBP_CSR_CFG_VALUE, value)
        reg = sf(reg, BBP_CSR_CFG_REGNUM, word)
        reg = sf(reg, BBP_CSR_CFG_BUSY, 1)
        reg = sf(reg, BBP_CSR_CFG_READ_CONTROL, 0)
        reg = sf(reg, BBP_CSR_CFG_BBP_RW_MODE, 1)
        wr(BBP_CSR_CFG, reg)
    }

    fun bbpR(word: Int): Int {
        waitBusy(BBP_CSR_CFG, BBP_CSR_CFG_BUSY, "BBP")
        var reg = 0
        reg = sf(reg, BBP_CSR_CFG_REGNUM, word)
        reg = sf(reg, BBP_CSR_CFG_BUSY, 1)
        reg = sf(reg, BBP_CSR_CFG_READ_CONTROL, 1)
        reg = sf(reg, BBP_CSR_CFG_BBP_RW_MODE, 1)
        wr(BBP_CSR_CFG, reg)
        reg = waitBusy(BBP_CSR_CFG, BBP_CSR_CFG_BUSY, "BBP")
        return gf(reg, BBP_CSR_CFG_VALUE)
    }

    fun rfW(word: Int, value: Int) {
        waitBusy(RF_CSR_CFG, RF_CSR_CFG_BUSY, "RFCSR")
        var reg = 0
        reg = sf(reg, RF_CSR_CFG_DATA, value)
        reg = sf(reg, RF_CSR_CFG_REGNUM, word)
        reg = sf(reg, RF_CSR_CFG_WRITE, 1)
        reg = sf(reg, RF_CSR_CFG_BUSY, 1)
        wr(RF_CSR_CFG, reg)
    }

    fun rfR(word: Int): Int {
        waitBusy(RF_CSR_CFG, RF_CSR_CFG_BUSY, "RFCSR")
        var reg = 0
        reg = sf(reg, RF_CSR_CFG_REGNUM, word)
        reg = sf(reg, RF_CSR_CFG_WRITE, 0)
        reg = sf(reg, RF_CSR_CFG_BUSY, 1)
        wr(RF_CSR_CFG, reg)
        reg = waitBusy(RF_CSR_CFG, RF_CSR_CFG_BUSY, "RFCSR")
        return gf(reg, RF_CSR_CFG_DATA)
    }

    private fun bbpWriteWithRxChain(word: Int, value: Int) {
        for (chain in 0 until rxChainNum) {
            var reg = bbpR(27)
            reg = sf(reg, BBP27_RX_CHAIN_SEL, chain)
            bbpW(27, reg)
            bbpW(word, value)
        }
    }

    // ---------------- Radyo açma (rt2800usb_set_device_state RADIO_ON) ----------------

    fun enableRadio() {
        // STATE_AWAKE
        hw.mcuRequest(MCU_WAKEUP, 0xff, 0, 2)
        Thread.sleep(1)

        // rt2800usb_enable_radio
        waitWpdmaReady()
        var reg = 0
        reg = sf(reg, USB_DMA_CFG_PHY_CLEAR, 0)
        reg = sf(reg, USB_DMA_CFG_RX_BULK_AGG_EN, 0)
        reg = sf(reg, USB_DMA_CFG_RX_BULK_AGG_TIMEOUT, 128)
        reg = sf(reg, USB_DMA_CFG_RX_BULK_AGG_LIMIT, ((128 * 2432) / 1024) - 3)
        reg = sf(reg, USB_DMA_CFG_RX_BULK_EN, 1)
        reg = sf(reg, USB_DMA_CFG_TX_BULK_EN, 1)
        wr(USB_DMA_CFG, reg)

        // rt2800_enable_radio
        waitWpdmaReady()
        initRegisters()
        log(loc("MAC register'ları hazır", "MAC registers ready"))

        waitBbpRfReady()
        wr(H2M_BBP_AGENT, 0)
        wr(H2M_MAILBOX_CSR, 0)
        wr(H2M_INT_SRC, 0)
        hw.mcuRequest(MCU_BOOT_SIGNAL, 0, 0, 0)
        Thread.sleep(1)

        waitBbpReady()
        initBbp()
        log(loc("BBP hazır", "BBP ready"))
        initRfcsr()
        log(loc("RF hazır (bw20 kalibrasyonu=0x%02x, bw40=0x%02x)", "RF ready (bw20 calibration=0x%02x, bw40=0x%02x)").format(calibrationBw20, calibrationBw40))

        Thread.sleep(1)
        hw.mcuRequest(MCU_CURRENT, 0, 0, 0)
        Thread.sleep(1)

        reg = rr(MAC_SYS_CTRL)
        reg = sf(reg, MAC_SYS_CTRL_ENABLE_TX, 1)
        reg = sf(reg, MAC_SYS_CTRL_ENABLE_RX, 0)
        wr(MAC_SYS_CTRL, reg)
        Thread.sleep(1)

        reg = rr(WPDMA_GLO_CFG)
        reg = sf(reg, WPDMA_GLO_CFG_ENABLE_TX_DMA, 1)
        reg = sf(reg, WPDMA_GLO_CFG_ENABLE_RX_DMA, 1)
        reg = sf(reg, WPDMA_GLO_CFG_TX_WRITEBACK_DONE, 1)
        wr(WPDMA_GLO_CFG, reg)

        reg = rr(MAC_SYS_CTRL)
        reg = sf(reg, MAC_SYS_CTRL_ENABLE_TX, 1)
        reg = sf(reg, MAC_SYS_CTRL_ENABLE_RX, 1)
        wr(MAC_SYS_CTRL, reg)

        // LED ayarları
        var word = ee[EE_LED_AG_CONF]
        hw.mcuRequest(MCU_LED_AG_CONF, 0xff, word and 0xff, (word ushr 8) and 0xff)
        word = ee[EE_LED_ACT_CONF]
        hw.mcuRequest(MCU_LED_ACT_CONF, 0xff, word and 0xff, (word ushr 8) and 0xff)
        word = ee[EE_LED_POLARITY]
        hw.mcuRequest(MCU_LED_LED_POLARITY, 0xff, word and 0xff, (word ushr 8) and 0xff)

        // Arayüz ayarları: MAC adresi, anten, filtre
        setMacAddress()
        configAnt()
        configFilter()
    }

    private fun waitWpdmaReady() {
        var reg = 0
        repeat(Rt2800Usb.REGISTER_BUSY_COUNT) {
            reg = rr(WPDMA_GLO_CFG)
            if (gf(reg, WPDMA_GLO_CFG_TX_DMA_BUSY) == 0 && gf(reg, WPDMA_GLO_CFG_RX_DMA_BUSY) == 0) return
            Thread.sleep(10)
        }
        throw Rt2800Usb.HwException(loc("WPDMA TX/RX meşgul [0x%08x]", "WPDMA TX/RX busy [0x%08x]").format(reg))
    }

    private fun waitBbpRfReady() {
        repeat(Rt2800Usb.REGISTER_BUSY_COUNT) {
            if (gf(rr(MAC_STATUS_CFG), MAC_STATUS_CFG_BBP_RF_BUSY) == 0) return
        }
        throw Rt2800Usb.HwException(loc("BBP/RF register erişimi başarısız", "BBP/RF register access failed"))
    }

    private fun waitBbpReady() {
        wr(H2M_BBP_AGENT, 0)
        wr(H2M_MAILBOX_CSR, 0)
        Thread.sleep(1)
        repeat(Rt2800Usb.REGISTER_BUSY_COUNT) {
            val v = bbpR(0)
            if (v != 0xff && v != 0x00) {
                log(loc("BBP versiyonu: 0x%02x", "BBP version: 0x%02x").format(v))
                return
            }
        }
        throw Rt2800Usb.HwException(loc("BBP register erişimi başarısız", "BBP register access failed"))
    }

    /** rt2800usb_init_registers (drv_init_registers) */
    private fun usbInitRegisters() {
        hw.waitCsrReady()
        val reg = rr(PBF_SYS_CTRL)
        wr(PBF_SYS_CTRL, reg and 0x00002000.inv())
        var r = 0
        r = sf(r, MAC_SYS_CTRL_RESET_CSR, 1)
        r = sf(r, MAC_SYS_CTRL_RESET_BBP, 1)
        wr(MAC_SYS_CTRL, r)
        hw.vendorRequestSw(Rt2800Usb.USB_DEVICE_MODE, 0, USB_MODE_RESET, Rt2800Usb.REGISTER_TIMEOUT)
        wr(MAC_SYS_CTRL, 0x00000000)
    }

    /** rt2800_init_registers — RT3572 / USB yolu */
    private fun initRegisters() {
        var reg: Int
        hw.disableWpdma()
        usbInitRegisters()

        wr(LEGACY_BASIC_RATE, 0x0000013f)
        wr(HT_BASIC_RATE, 0x00008003)
        wr(MAC_SYS_CTRL, 0x00000000)
        reg = rr(BCN_TIME_CFG)
        reg = sf(reg, BCN_TIME_CFG_BEACON_INTERVAL, 1600)
        reg = sf(reg, BCN_TIME_CFG_TSF_TICKING, 0)
        reg = sf(reg, BCN_TIME_CFG_TSF_SYNC, 0)
        reg = sf(reg, BCN_TIME_CFG_TBTT_ENABLE, 0)
        reg = sf(reg, BCN_TIME_CFG_BEACON_GEN, 0)
        reg = sf(reg, BCN_TIME_CFG_TX_TIME_COMPENSATE, 0)
        wr(BCN_TIME_CFG, reg)
        configFilter()
        reg = rr(BKOFF_SLOT_CFG)
        reg = sf(reg, BKOFF_SLOT_CFG_SLOT_TIME, 9)
        reg = sf(reg, BKOFF_SLOT_CFG_CC_DELAY_TIME, 2)
        wr(BKOFF_SLOT_CFG, reg)
        wr(TX_SW_CFG0, 0x00000400)
        wr(TX_SW_CFG1, 0x00080606)
        reg = rr(TX_LINK_CFG)
        reg = sf(reg, TX_LINK_CFG_REMOTE_MFB_LIFETIME, 32)
        reg = sf(reg, TX_LINK_CFG_MFB_ENABLE, 0)
        reg = sf(reg, TX_LINK_CFG_REMOTE_UMFS_ENABLE, 0)
        reg = sf(reg, TX_LINK_CFG_TX_MRQ_EN, 0)
        reg = sf(reg, TX_LINK_CFG_TX_RDG_EN, 0)
        reg = sf(reg, TX_LINK_CFG_TX_CF_ACK_EN, 1)
        reg = sf(reg, TX_LINK_CFG_REMOTE_MFB, 0)
        reg = sf(reg, TX_LINK_CFG_REMOTE_MFS, 0)
        wr(TX_LINK_CFG, reg)
        reg = rr(TX_TIMEOUT_CFG)
        reg = sf(reg, TX_TIMEOUT_CFG_MPDU_LIFETIME, 9)
        reg = sf(reg, TX_TIMEOUT_CFG_RX_ACK_TIMEOUT, 32)
        reg = sf(reg, TX_TIMEOUT_CFG_TX_OP_TIMEOUT, 10)
        wr(TX_TIMEOUT_CFG, reg)
        reg = rr(MAX_LEN_CFG)
        reg = sf(reg, MAX_LEN_CFG_MAX_MPDU, 3840)  // AGGREGATION_SIZE
        reg = sf(reg, MAX_LEN_CFG_MAX_PSDU, 3)  // USB: max_psdu = 3
        reg = sf(reg, MAX_LEN_CFG_MIN_PSDU, 10)
        reg = sf(reg, MAX_LEN_CFG_MIN_MPDU, 10)
        wr(MAX_LEN_CFG, reg)
        reg = rr(LED_CFG)
        reg = sf(reg, LED_CFG_ON_PERIOD, 70)
        reg = sf(reg, LED_CFG_OFF_PERIOD, 30)
        reg = sf(reg, LED_CFG_SLOW_BLINK_PERIOD, 3)
        reg = sf(reg, LED_CFG_R_LED_MODE, 3)
        reg = sf(reg, LED_CFG_G_LED_MODE, 3)
        reg = sf(reg, LED_CFG_Y_LED_MODE, 3)
        reg = sf(reg, LED_CFG_LED_POLAR, 1)
        wr(LED_CFG, reg)
        wr(PBF_MAX_PCNT, 0x1f3fbf9f)
        reg = rr(TX_RTY_CFG)
        reg = sf(reg, TX_RTY_CFG_SHORT_RTY_LIMIT, 2)
        reg = sf(reg, TX_RTY_CFG_LONG_RTY_LIMIT, 2)
        reg = sf(reg, TX_RTY_CFG_LONG_RTY_THRE, 2000)
        reg = sf(reg, TX_RTY_CFG_NON_AGG_RTY_MODE, 0)
        reg = sf(reg, TX_RTY_CFG_AGG_RTY_MODE, 0)
        reg = sf(reg, TX_RTY_CFG_TX_AUTO_FB_ENABLE, 1)
        wr(TX_RTY_CFG, reg)
        reg = rr(AUTO_RSP_CFG)
        reg = sf(reg, AUTO_RSP_CFG_AUTORESPONDER, 1)
        reg = sf(reg, AUTO_RSP_CFG_BAC_ACK_POLICY, 1)
        reg = sf(reg, AUTO_RSP_CFG_CTS_40_MMODE, 1)
        reg = sf(reg, AUTO_RSP_CFG_CTS_40_MREF, 0)
        reg = sf(reg, AUTO_RSP_CFG_AR_PREAMBLE, 0)
        reg = sf(reg, AUTO_RSP_CFG_DUAL_CTS_EN, 0)
        reg = sf(reg, AUTO_RSP_CFG_ACK_CTS_PSM_BIT, 0)
        wr(AUTO_RSP_CFG, reg)
        reg = rr(CCK_PROT_CFG)
        reg = sf(reg, CCK_PROT_CFG_PROTECT_RATE, 3)
        reg = sf(reg, CCK_PROT_CFG_PROTECT_CTRL, 0)
        reg = sf(reg, CCK_PROT_CFG_PROTECT_NAV_SHORT, 1)
        reg = sf(reg, CCK_PROT_CFG_TX_OP_ALLOW_CCK, 1)
        reg = sf(reg, CCK_PROT_CFG_TX_OP_ALLOW_OFDM, 1)
        reg = sf(reg, CCK_PROT_CFG_TX_OP_ALLOW_MM20, 1)
        reg = sf(reg, CCK_PROT_CFG_TX_OP_ALLOW_MM40, 0)
        reg = sf(reg, CCK_PROT_CFG_TX_OP_ALLOW_GF20, 1)
        reg = sf(reg, CCK_PROT_CFG_TX_OP_ALLOW_GF40, 0)
        reg = sf(reg, CCK_PROT_CFG_RTS_TH_EN, 0)
        wr(CCK_PROT_CFG, reg)
        reg = rr(OFDM_PROT_CFG)
        reg = sf(reg, OFDM_PROT_CFG_PROTECT_RATE, 3)
        reg = sf(reg, OFDM_PROT_CFG_PROTECT_CTRL, 0)
        reg = sf(reg, OFDM_PROT_CFG_PROTECT_NAV_SHORT, 1)
        reg = sf(reg, OFDM_PROT_CFG_TX_OP_ALLOW_CCK, 1)
        reg = sf(reg, OFDM_PROT_CFG_TX_OP_ALLOW_OFDM, 1)
        reg = sf(reg, OFDM_PROT_CFG_TX_OP_ALLOW_MM20, 1)
        reg = sf(reg, OFDM_PROT_CFG_TX_OP_ALLOW_MM40, 0)
        reg = sf(reg, OFDM_PROT_CFG_TX_OP_ALLOW_GF20, 1)
        reg = sf(reg, OFDM_PROT_CFG_TX_OP_ALLOW_GF40, 0)
        reg = sf(reg, OFDM_PROT_CFG_RTS_TH_EN, 0)
        wr(OFDM_PROT_CFG, reg)
        reg = rr(MM20_PROT_CFG)
        reg = sf(reg, MM20_PROT_CFG_PROTECT_RATE, 0x4004)
        reg = sf(reg, MM20_PROT_CFG_PROTECT_CTRL, 1)
        reg = sf(reg, MM20_PROT_CFG_PROTECT_NAV_SHORT, 1)
        reg = sf(reg, MM20_PROT_CFG_TX_OP_ALLOW_CCK, 0)
        reg = sf(reg, MM20_PROT_CFG_TX_OP_ALLOW_OFDM, 1)
        reg = sf(reg, MM20_PROT_CFG_TX_OP_ALLOW_MM20, 1)
        reg = sf(reg, MM20_PROT_CFG_TX_OP_ALLOW_MM40, 0)
        reg = sf(reg, MM20_PROT_CFG_TX_OP_ALLOW_GF20, 1)
        reg = sf(reg, MM20_PROT_CFG_TX_OP_ALLOW_GF40, 0)
        reg = sf(reg, MM20_PROT_CFG_RTS_TH_EN, 0)
        wr(MM20_PROT_CFG, reg)
        reg = rr(MM40_PROT_CFG)
        reg = sf(reg, MM40_PROT_CFG_PROTECT_RATE, 0x4084)
        reg = sf(reg, MM40_PROT_CFG_PROTECT_CTRL, 1)
        reg = sf(reg, MM40_PROT_CFG_PROTECT_NAV_SHORT, 1)
        reg = sf(reg, MM40_PROT_CFG_TX_OP_ALLOW_CCK, 0)
        reg = sf(reg, MM40_PROT_CFG_TX_OP_ALLOW_OFDM, 1)
        reg = sf(reg, MM40_PROT_CFG_TX_OP_ALLOW_MM20, 1)
        reg = sf(reg, MM40_PROT_CFG_TX_OP_ALLOW_MM40, 1)
        reg = sf(reg, MM40_PROT_CFG_TX_OP_ALLOW_GF20, 1)
        reg = sf(reg, MM40_PROT_CFG_TX_OP_ALLOW_GF40, 1)
        reg = sf(reg, MM40_PROT_CFG_RTS_TH_EN, 0)
        wr(MM40_PROT_CFG, reg)
        reg = rr(GF20_PROT_CFG)
        reg = sf(reg, GF20_PROT_CFG_PROTECT_RATE, 0x4004)
        reg = sf(reg, GF20_PROT_CFG_PROTECT_CTRL, 1)
        reg = sf(reg, GF20_PROT_CFG_PROTECT_NAV_SHORT, 1)
        reg = sf(reg, GF20_PROT_CFG_TX_OP_ALLOW_CCK, 0)
        reg = sf(reg, GF20_PROT_CFG_TX_OP_ALLOW_OFDM, 1)
        reg = sf(reg, GF20_PROT_CFG_TX_OP_ALLOW_MM20, 1)
        reg = sf(reg, GF20_PROT_CFG_TX_OP_ALLOW_MM40, 0)
        reg = sf(reg, GF20_PROT_CFG_TX_OP_ALLOW_GF20, 1)
        reg = sf(reg, GF20_PROT_CFG_TX_OP_ALLOW_GF40, 0)
        reg = sf(reg, GF20_PROT_CFG_RTS_TH_EN, 0)
        wr(GF20_PROT_CFG, reg)
        reg = rr(GF40_PROT_CFG)
        reg = sf(reg, GF40_PROT_CFG_PROTECT_RATE, 0x4084)
        reg = sf(reg, GF40_PROT_CFG_PROTECT_CTRL, 1)
        reg = sf(reg, GF40_PROT_CFG_PROTECT_NAV_SHORT, 1)
        reg = sf(reg, GF40_PROT_CFG_TX_OP_ALLOW_CCK, 0)
        reg = sf(reg, GF40_PROT_CFG_TX_OP_ALLOW_OFDM, 1)
        reg = sf(reg, GF40_PROT_CFG_TX_OP_ALLOW_MM20, 1)
        reg = sf(reg, GF40_PROT_CFG_TX_OP_ALLOW_MM40, 1)
        reg = sf(reg, GF40_PROT_CFG_TX_OP_ALLOW_GF20, 1)
        reg = sf(reg, GF40_PROT_CFG_TX_OP_ALLOW_GF40, 1)
        reg = sf(reg, GF40_PROT_CFG_RTS_TH_EN, 0)
        wr(GF40_PROT_CFG, reg)
        wr(PBF_CFG, 0xf40006)
        reg = rr(WPDMA_GLO_CFG)
        reg = sf(reg, WPDMA_GLO_CFG_ENABLE_TX_DMA, 0)
        reg = sf(reg, WPDMA_GLO_CFG_TX_DMA_BUSY, 0)
        reg = sf(reg, WPDMA_GLO_CFG_ENABLE_RX_DMA, 0)
        reg = sf(reg, WPDMA_GLO_CFG_RX_DMA_BUSY, 0)
        reg = sf(reg, WPDMA_GLO_CFG_WP_DMA_BURST_SIZE, 3)
        reg = sf(reg, WPDMA_GLO_CFG_TX_WRITEBACK_DONE, 0)
        reg = sf(reg, WPDMA_GLO_CFG_BIG_ENDIAN, 0)
        reg = sf(reg, WPDMA_GLO_CFG_RX_HDR_SCATTER, 0)
        reg = sf(reg, WPDMA_GLO_CFG_HDR_SEG_LEN, 0)
        wr(WPDMA_GLO_CFG, reg)
        reg = rr(TXOP_CTRL_CFG)
        reg = sf(reg, TXOP_CTRL_CFG_TIMEOUT_TRUN_EN, 1)
        reg = sf(reg, TXOP_CTRL_CFG_AC_TRUN_EN, 1)
        reg = sf(reg, TXOP_CTRL_CFG_TXRATEGRP_TRUN_EN, 1)
        reg = sf(reg, TXOP_CTRL_CFG_USER_MODE_TRUN_EN, 1)
        reg = sf(reg, TXOP_CTRL_CFG_MIMO_PS_TRUN_EN, 1)
        reg = sf(reg, TXOP_CTRL_CFG_RESERVED_TRUN_EN, 1)
        reg = sf(reg, TXOP_CTRL_CFG_LSIG_TXOP_EN, 0)
        reg = sf(reg, TXOP_CTRL_CFG_EXT_CCA_EN, 0)
        reg = sf(reg, TXOP_CTRL_CFG_EXT_CCA_DLY, 88)
        reg = sf(reg, TXOP_CTRL_CFG_EXT_CWMIN, 0)
        wr(TXOP_CTRL_CFG, reg)
        wr(TXOP_HLDR_ET, 0x00000002)
        reg = rr(TX_RTS_CFG)
        reg = sf(reg, TX_RTS_CFG_AUTO_RTS_RETRY_LIMIT, 7)
        reg = sf(reg, TX_RTS_CFG_RTS_THRES, 2353)  // IEEE80211_MAX_RTS_THRESHOLD
        reg = sf(reg, TX_RTS_CFG_RTS_FBK_EN, 1)
        wr(TX_RTS_CFG, reg)
        wr(EXP_ACK_TIME, 0x002400ca)
        reg = rr(XIFS_TIME_CFG)
        reg = sf(reg, XIFS_TIME_CFG_CCKM_SIFS_TIME, 16)
        reg = sf(reg, XIFS_TIME_CFG_OFDM_SIFS_TIME, 16)
        reg = sf(reg, XIFS_TIME_CFG_OFDM_XIFS_TIME, 4)
        reg = sf(reg, XIFS_TIME_CFG_EIFS, 314)
        reg = sf(reg, XIFS_TIME_CFG_BB_RXEND_ENABLE, 1)
        wr(XIFS_TIME_CFG, reg)
        wr(PWR_PIN_CFG, 0x00000003)
        clearKeysAndBeacons()
        reg = rr(US_CYC_CNT)
        reg = sf(reg, US_CYC_CNT_CLOCK_CYCLE, 30)
        wr(US_CYC_CNT, reg)
        reg = rr(HT_FBK_CFG0)
        reg = sf(reg, HT_FBK_CFG0_HTMCS0FBK, 0)
        reg = sf(reg, HT_FBK_CFG0_HTMCS1FBK, 0)
        reg = sf(reg, HT_FBK_CFG0_HTMCS2FBK, 1)
        reg = sf(reg, HT_FBK_CFG0_HTMCS3FBK, 2)
        reg = sf(reg, HT_FBK_CFG0_HTMCS4FBK, 3)
        reg = sf(reg, HT_FBK_CFG0_HTMCS5FBK, 4)
        reg = sf(reg, HT_FBK_CFG0_HTMCS6FBK, 5)
        reg = sf(reg, HT_FBK_CFG0_HTMCS7FBK, 6)
        wr(HT_FBK_CFG0, reg)
        reg = rr(HT_FBK_CFG1)
        reg = sf(reg, HT_FBK_CFG1_HTMCS8FBK, 8)
        reg = sf(reg, HT_FBK_CFG1_HTMCS9FBK, 8)
        reg = sf(reg, HT_FBK_CFG1_HTMCS10FBK, 9)
        reg = sf(reg, HT_FBK_CFG1_HTMCS11FBK, 10)
        reg = sf(reg, HT_FBK_CFG1_HTMCS12FBK, 11)
        reg = sf(reg, HT_FBK_CFG1_HTMCS13FBK, 12)
        reg = sf(reg, HT_FBK_CFG1_HTMCS14FBK, 13)
        reg = sf(reg, HT_FBK_CFG1_HTMCS15FBK, 14)
        wr(HT_FBK_CFG1, reg)
        reg = rr(LG_FBK_CFG0)
        reg = sf(reg, LG_FBK_CFG0_OFDMMCS0FBK, 8)
        reg = sf(reg, LG_FBK_CFG0_OFDMMCS1FBK, 8)
        reg = sf(reg, LG_FBK_CFG0_OFDMMCS2FBK, 9)
        reg = sf(reg, LG_FBK_CFG0_OFDMMCS3FBK, 10)
        reg = sf(reg, LG_FBK_CFG0_OFDMMCS4FBK, 11)
        reg = sf(reg, LG_FBK_CFG0_OFDMMCS5FBK, 12)
        reg = sf(reg, LG_FBK_CFG0_OFDMMCS6FBK, 13)
        reg = sf(reg, LG_FBK_CFG0_OFDMMCS7FBK, 14)
        wr(LG_FBK_CFG0, reg)
        reg = rr(LG_FBK_CFG1)
        reg = sf(reg, LG_FBK_CFG0_CCKMCS0FBK, 0)
        reg = sf(reg, LG_FBK_CFG0_CCKMCS1FBK, 0)
        reg = sf(reg, LG_FBK_CFG0_CCKMCS2FBK, 1)
        reg = sf(reg, LG_FBK_CFG0_CCKMCS3FBK, 2)
        wr(LG_FBK_CFG1, reg)
        reg = rr(AMPDU_BA_WINSIZE)
        reg = sf(reg, AMPDU_BA_WINSIZE_FORCE_WINSIZE_ENABLE, 0)
        reg = sf(reg, AMPDU_BA_WINSIZE_FORCE_WINSIZE, 0)
        wr(AMPDU_BA_WINSIZE, reg)
        reg = rr(RX_STA_CNT0)
        reg = rr(RX_STA_CNT1)
        reg = rr(RX_STA_CNT2)
        reg = rr(TX_STA_CNT0)
        reg = rr(TX_STA_CNT1)
        reg = rr(TX_STA_CNT2)
        reg = rr(INT_TIMER_CFG)
        reg = sf(reg, INT_TIMER_CFG_PRE_TBTT_TIMER, 6 shl 4)
        wr(INT_TIMER_CFG, reg)
        reg = rr(CH_TIME_CFG)
        reg = sf(reg, CH_TIME_CFG_EIFS_BUSY, 1)
        reg = sf(reg, CH_TIME_CFG_NAV_BUSY, 1)
        reg = sf(reg, CH_TIME_CFG_RX_BUSY, 1)
        reg = sf(reg, CH_TIME_CFG_TX_BUSY, 1)
        reg = sf(reg, CH_TIME_CFG_TMR_EN, 1)
        wr(CH_TIME_CFG, reg)
    }

    private fun clearKeysAndBeacons() {
        // Şifreleme anahtarlarını temizle
        for (i in 0 until 4) wr(SHARED_KEY_MODE_BASE + i * 4, 0)
        // WCID tablosu: 256 x 8 bayt 0xff (rt2800_config_wcid, address = NULL)
        hw.multiWrite(MAC_WCID_BASE, ByteArray(256 * 8) { 0xff.toByte() }, 0, 256 * 8)
        // WCID öznitelikleri: 256 x 4 bayt 0
        hw.multiWrite(MAC_WCID_ATTRIBUTE_BASE, ByteArray(256 * 4), 0, 256 * 4)
        // IV/EIV tablosu: 256 x 8 bayt 0
        hw.multiWrite(MAC_IVEIV_TABLE_BASE, ByteArray(256 * 8), 0, 256 * 8)
        // 8 beacon yuvasının TXWI'si (16 bayt) sıfırlanır
        for (i in 0 until 8) {
            val base = when {
                i < 4 -> HW_BEACON_BASE0 + i * 0x0200
                i < 6 -> HW_BEACON_BASE4 + (i - 4) * 0x0200
                else -> HW_BEACON_BASE6 - (i - 6) * 0x0200
            }
            hw.multiWrite(base, ByteArray(16), 0, 16)
        }
    }

    /** rt2800_config_filter (FIF_ALLMULTI, monitor değil) */
    fun configFilter() {
        var reg = rr(RX_FILTER_CFG)
        reg = sf(reg, RX_FILTER_CFG_DROP_CRC_ERROR, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_PHY_ERROR, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_NOT_TO_ME, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_NOT_MY_BSSD, if (lowPower) 1 else 0)
        reg = sf(reg, RX_FILTER_CFG_DROP_VER_ERROR, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_MULTICAST, 0)
        reg = sf(reg, RX_FILTER_CFG_DROP_BROADCAST, 0)
        reg = sf(reg, RX_FILTER_CFG_DROP_DUPLICATE, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_CF_END_ACK, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_CF_END, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_ACK, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_CTS, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_RTS, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_PSPOLL, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_BA, 0)
        reg = sf(reg, RX_FILTER_CFG_DROP_BAR, 1)
        reg = sf(reg, RX_FILTER_CFG_DROP_CNTL, 1)
        wr(RX_FILTER_CFG, reg)
    }

    /**
     * Ekran kapalıyken tasarruf: tek TX/RX zinciri (diğer zincirin RF/LNA/PA blokları kapanır)
     * ve yalnızca kendi router'ımızın çerçeveleri (komşu ağların beacon'ları işlenmez).
     */
    fun setPowerSave(on: Boolean) {
        if (on == lowPower) return
        lowPower = on
        configAnt()
        if (currentChannel != 0) setChannel(currentChannel)
        configFilter()
        log(if (on) loc("🌙 Tasarruf modu: tek anten zinciri, komşu ağlar filtreleniyor", "🌙 Power saving: single antenna chain, filtering nearby networks") else loc("☀️ Tasarruf modu kapandı", "☀️ Power saving off"))
    }

    private fun setMacAddress() {
        val m = mac.map { it.toInt() and 0xff }
        wr(MAC_ADDR_DW0, m[0] or (m[1] shl 8) or (m[2] shl 16) or (m[3] shl 24))
        wr(MAC_ADDR_DW1, m[4] or (m[5] shl 8) or (0xff shl 16))  // UNICAST_TO_ME_MASK = 0xff
    }

    /** rt2800_config_ant (BT coexist yok) */
    private fun configAnt() {
        var r1 = bbpR(1)
        var r3 = bbpR(3)
        when (txChainNum) {
            1 -> r1 = sf(r1, BBP1_TX_ANTENNA, 0)
            2 -> r1 = sf(r1, BBP1_TX_ANTENNA, 2)
            3 -> r1 = sf(r1, BBP1_TX_ANTENNA, 2)
        }
        when (rxChainNum) {
            1 -> r3 = sf(r3, BBP3_RX_ANTENNA, 0)
            2 -> r3 = sf(r3, BBP3_RX_ANTENNA, 1)
            3 -> r3 = sf(r3, BBP3_RX_ANTENNA, 2)
        }
        bbpW(3, r3)
        bbpW(1, r1)
    }

    // ---------------- BBP / RF başlatma ----------------

    private fun initBbp() {
        // rt2800_init_bbp_3572
        bbpW(31, 0x08)
        bbpW(65, 0x2c)
        bbpW(66, 0x38)
        bbpW(69, 0x12)
        bbpW(73, 0x10)
        bbpW(70, 0x0a)
        bbpW(79, 0x13)
        bbpW(80, 0x05)
        bbpW(81, 0x33)
        bbpW(82, 0x62)
        bbpW(83, 0x6a)
        bbpW(84, 0x99)
        bbpW(86, 0x00)
        bbpW(91, 0x04)
        bbpW(92, 0x00)
        bbpW(103, 0xc0)
        bbpW(105, 0x05)
        bbpW(106, 0x35)
        // rt2800_disable_unused_dac_adc
        var value = bbpR(138)
        if (gf(ee[EE_NIC_CONF0], EEPROM_NIC_CONF0_TXPATH) == 1) value = value or 0x20
        if (gf(ee[EE_NIC_CONF0], EEPROM_NIC_CONF0_RXPATH) == 1) value = value and 0x02.inv()
        bbpW(138, value)

        // EEPROM'daki ek BBP değerleri
        for (i in 0 until EE_BBP_SIZE) {
            val w = ee[EE_BBP_START + i]
            if (w != 0xffff && w != 0x0000) {
                bbpW(gf(w, EEPROM_BBP_REG_ID), gf(w, EEPROM_BBP_VALUE))
            }
        }
    }

    private fun rfInitCalibration(rfReg: Int) {
        var rfcsr = rfR(rfReg)
        rfcsr = sf(rfcsr, 0x80, 1)
        rfW(rfReg, rfcsr)
        Thread.sleep(1)
        rfcsr = sf(rfcsr, 0x80, 0)
        rfW(rfReg, rfcsr)
    }

    /** rt2800_init_rfcsr_3572 */
    private fun initRfcsr() {
        var rfcsr: Int
        var reg: Int
        rfInitCalibration(30)
        rfW(0, 0x70)
        rfW(1, 0x81)
        rfW(2, 0xf1)
        rfW(3, 0x02)
        rfW(4, 0x4c)
        rfW(5, 0x05)
        rfW(6, 0x4a)
        rfW(7, 0xd8)
        rfW(9, 0xc3)
        rfW(10, 0xf1)
        rfW(11, 0xb9)
        rfW(12, 0x70)
        rfW(13, 0x65)
        rfW(14, 0xa0)
        rfW(15, 0x53)
        rfW(16, 0x4c)
        rfW(17, 0x23)
        rfW(18, 0xac)
        rfW(19, 0x93)
        rfW(20, 0xb3)
        rfW(21, 0xd0)
        rfW(22, 0x00)
        rfW(23, 0x3c)
        rfW(24, 0x16)
        rfW(25, 0x15)
        rfW(26, 0x85)
        rfW(27, 0x00)
        rfW(28, 0x00)
        rfW(29, 0x9b)
        rfW(30, 0x09)
        rfW(31, 0x10)
        rfcsr = rfR(6)
        rfcsr = sf(rfcsr, RFCSR6_R2, 1)
        rfW(6, rfcsr)
        reg = rr(LDO_CFG0)
        reg = sf(reg, LDO_CFG0_LDO_CORE_VLEVEL, 3)
        reg = sf(reg, LDO_CFG0_BGSEL, 1)
        wr(LDO_CFG0, reg)
        Thread.sleep(1)
        reg = rr(LDO_CFG0)
        reg = sf(reg, LDO_CFG0_LDO_CORE_VLEVEL, 0)
        reg = sf(reg, LDO_CFG0_BGSEL, 1)
        wr(LDO_CFG0, reg)
        rxFilterCalibration()
        // rt2800_led_open_drain_enable
        reg = rr(OPT_14_CSR)
        reg = sf(reg, OPT_14_CSR_BIT0, 1)
        wr(OPT_14_CSR, reg)
        // rt2800_normal_mode_setup_3xxx (RT3572 yolu)
        rfcsr = rfR(17)
        rfcsr = sf(rfcsr, RFCSR17_TX_LO1_EN, 0)
        if (txmixerGain24g >= 2) rfcsr = sf(rfcsr, RFCSR17_TXMIXER_GAIN, txmixerGain24g)
        rfW(17, rfcsr)
    }

    private fun initRxFilter(bw40: Boolean, filterTarget: Int): Int {
        var overtuned = 0
        var rfcsr24 = if (bw40) 0x27 else 0x07
        rfW(24, rfcsr24)

        var bbp = bbpR(4)
        bbp = sf(bbp, BBP4_BANDWIDTH, if (bw40) 2 else 0)
        bbpW(4, bbp)

        var rfcsr = rfR(31)
        rfcsr = sf(rfcsr, RFCSR31_RX_H20M, bw40)
        rfW(31, rfcsr)

        rfcsr = rfR(22)
        rfcsr = sf(rfcsr, RFCSR22_BASEBAND_LOOPBACK, 1)
        rfW(22, rfcsr)

        bbpW(24, 0)
        var passband = 0
        for (i in 0 until 100) {
            bbpW(25, 0x90)
            Thread.sleep(1)
            passband = bbpR(55)
            if (passband != 0) break
        }

        bbpW(24, 0x06)
        for (i in 0 until 100) {
            bbpW(25, 0x90)
            Thread.sleep(1)
            val stopband = bbpR(55)
            if ((passband - stopband) <= filterTarget) {
                rfcsr24++
                if ((passband - stopband) == filterTarget) overtuned++
            } else {
                break
            }
            rfW(24, rfcsr24 and 0xff)
        }
        if (overtuned != 0) rfcsr24--
        rfcsr24 = rfcsr24 and 0xff
        rfW(24, rfcsr24)
        return rfcsr24
    }

    private fun rxFilterCalibration() {
        calibrationBw20 = initRxFilter(false, 0x13)
        calibrationBw40 = initRxFilter(true, 0x15)
        bbp25 = bbpR(25)
        bbp26 = bbpR(26)
        bbpW(24, 0)
        var rfcsr = rfR(22)
        rfcsr = sf(rfcsr, RFCSR22_BASEBAND_LOOPBACK, 0)
        rfW(22, rfcsr)
        var bbp = bbpR(4)
        bbp = sf(bbp, BBP4_BANDWIDTH, 0)
        bbpW(4, bbp)
    }

    // ---------------- Kanal ayarı ----------------

    private fun configLnaGain(channel: Int) {
        lnaGain = when {
            channel <= 14 -> gf(ee[EE_LNA], EEPROM_LNA_BG)
            channel <= 64 -> gf(ee[EE_LNA], EEPROM_LNA_A0)
            channel <= 128 -> gf(ee[EE_RSSI_BG2], EEPROM_RSSI_BG2_LNA_A1)
            else -> gf(ee[EE_RSSI_A2], EEPROM_RSSI_A2_LNA_A2)
        }
    }

    private fun txpowerToDev(channel: Int, p: Int): Int =
        if (channel <= 14) p.coerceIn(0, 31) else p.coerceIn(-7, 15)

    /** rt2800_config (kanal değişimi): lna_gain + config_channel (yalnızca 20 MHz) */
    fun setChannel(channel: Int) {
        val idx = RF_VALS_3X.indexOfFirst { it[0] == channel }
        require(idx >= 0) { loc("Desteklenmeyen kanal $channel", "Unsupported channel $channel") }
        val rf = RF_VALS_3X[idx]

        val p1raw: Int
        val p2raw: Int
        if (idx < 14) {
            p1raw = eeByte(EE_TXPOWER_BG1, idx)
            p2raw = eeByte(EE_TXPOWER_BG2, idx)
        } else {
            p1raw = eeByte(EE_TXPOWER_A1, idx - 14)
            p2raw = eeByte(EE_TXPOWER_A2, idx - 14)
        }
        configLnaGain(channel)
        val power1 = txpowerToDev(channel, p1raw)
        val power2 = txpowerToDev(channel, p2raw)

        configChannelRf3052(channel, rf[1], rf[2], rf[3], power1, power2)

        // --- rt2800_config_channel genel kısım (RT3572) ---
        bbpW(62, (0x37 - lnaGain) and 0xff)
        bbpW(63, (0x37 - lnaGain) and 0xff)
        bbpW(64, (0x37 - lnaGain) and 0xff)
        bbpW(86, 0)

        if (channel <= 14) {
            if (extLnaBg) {
                bbpW(82, 0x62)
                bbpW(82, 0x62)
                bbpW(75, 0x46)
            } else {
                bbpW(82, 0x84)
                bbpW(75, 0x50)
            }
        } else {
            bbpW(82, 0x94)
            if (extLnaA) bbpW(75, 0x46) else bbpW(75, 0x50)
        }

        var reg = rr(TX_BAND_CFG)
        reg = sf(reg, TX_BAND_CFG_HT40_MINUS, 0)
        reg = sf(reg, TX_BAND_CFG_A, channel > 14)
        reg = sf(reg, TX_BAND_CFG_BG, channel <= 14)
        wr(TX_BAND_CFG, reg)

        rfW(8, 0)

        var txPin = 0
        if (txChainNum >= 3) {
            txPin = sf(txPin, TX_PIN_CFG_PA_PE_A2_EN, channel > 14)
            txPin = sf(txPin, TX_PIN_CFG_PA_PE_G2_EN, channel <= 14)
        }
        if (txChainNum >= 2) {
            txPin = sf(txPin, TX_PIN_CFG_PA_PE_A1_EN, channel > 14)
            txPin = sf(txPin, TX_PIN_CFG_PA_PE_G1_EN, channel <= 14)
        }
        if (txChainNum >= 1) {
            txPin = sf(txPin, TX_PIN_CFG_PA_PE_A0_EN, channel > 14)
            txPin = if (btCoexist) sf(txPin, TX_PIN_CFG_PA_PE_G0_EN, 1)
                    else sf(txPin, TX_PIN_CFG_PA_PE_G0_EN, channel <= 14)
        }
        if (rxChainNum >= 3) {
            txPin = sf(txPin, TX_PIN_CFG_LNA_PE_A2_EN, 1)
            txPin = sf(txPin, TX_PIN_CFG_LNA_PE_G2_EN, 1)
        }
        if (rxChainNum >= 2) {
            txPin = sf(txPin, TX_PIN_CFG_LNA_PE_A1_EN, 1)
            txPin = sf(txPin, TX_PIN_CFG_LNA_PE_G1_EN, 1)
        }
        if (rxChainNum >= 1) {
            txPin = sf(txPin, TX_PIN_CFG_LNA_PE_A0_EN, 1)
            txPin = sf(txPin, TX_PIN_CFG_LNA_PE_G0_EN, 1)
        }
        txPin = sf(txPin, TX_PIN_CFG_RFTR_EN, 1)
        txPin = sf(txPin, TX_PIN_CFG_TRSW_EN, 1)
        wr(TX_PIN_CFG, txPin)

        rfW(8, 0x80)
        // AGC init
        val agc = if (channel <= 14) 0x1c + 2 * lnaGain else 0x22 + (lnaGain * 5) / 3
        bbpWriteWithRxChain(66, agc and 0xff)

        var bbp = bbpR(4)
        bbp = sf(bbp, BBP4_BANDWIDTH, 0)
        bbpW(4, bbp)
        bbp = bbpR(3)
        bbp = sf(bbp, BBP3_HT40_MINUS, 0)
        bbpW(3, bbp)

        Thread.sleep(1)
        rr(CH_IDLE_STA); rr(CH_BUSY_STA); rr(CH_BUSY_STA_SEC)
        currentChannel = channel
    }

    /** rt2800_config_channel_rf3052 (20 MHz) */
    private fun configChannelRf3052(channel: Int, rf1: Int, rf2: Int, rf3: Int, power1: Int, power2: Int) {
        if (channel <= 14) {
            bbpW(25, bbp25)
            bbpW(26, bbp26)
        } else {
            bbpW(25, 0x09)
            bbpW(26, 0xff)
        }

        rfW(2, rf1)
        rfW(3, rf3)

        var rfcsr = rfR(6)
        rfcsr = sf(rfcsr, RFCSR6_R1, rf2)
        rfcsr = sf(rfcsr, RFCSR6_TXDIV, if (channel <= 14) 2 else 1)
        rfW(6, rfcsr)

        rfcsr = rfR(5)
        rfcsr = sf(rfcsr, RFCSR5_R1, if (channel <= 14) 1 else 2)
        rfW(5, rfcsr)

        rfcsr = rfR(12)
        if (channel <= 14) {
            rfcsr = sf(rfcsr, RFCSR12_DR0, 3)
            rfcsr = sf(rfcsr, RFCSR12_TX_POWER, power1)
        } else {
            rfcsr = sf(rfcsr, RFCSR12_DR0, 7)
            rfcsr = sf(rfcsr, RFCSR12_TX_POWER, (power1 and 0x3) or ((power1 and 0xC) shl 1))
        }
        rfW(12, rfcsr)

        rfcsr = rfR(13)
        if (channel <= 14) {
            rfcsr = sf(rfcsr, RFCSR13_DR0, 3)
            rfcsr = sf(rfcsr, RFCSR13_TX_POWER, power2)
        } else {
            rfcsr = sf(rfcsr, RFCSR13_DR0, 7)
            rfcsr = sf(rfcsr, RFCSR13_TX_POWER, (power2 and 0x3) or ((power2 and 0xC) shl 1))
        }
        rfW(13, rfcsr)

        rfcsr = rfR(1)
        rfcsr = sf(rfcsr, RFCSR1_RX0_PD, 0)
        rfcsr = sf(rfcsr, RFCSR1_TX0_PD, 0)
        rfcsr = sf(rfcsr, RFCSR1_RX1_PD, 0)
        rfcsr = sf(rfcsr, RFCSR1_TX1_PD, 0)
        rfcsr = sf(rfcsr, RFCSR1_RX2_PD, 0)
        rfcsr = sf(rfcsr, RFCSR1_TX2_PD, 0)
        if (btCoexist) {
            if (channel <= 14) {
                rfcsr = sf(rfcsr, RFCSR1_RX0_PD, 1)
                rfcsr = sf(rfcsr, RFCSR1_TX0_PD, 1)
            }
            rfcsr = sf(rfcsr, RFCSR1_RX2_PD, 1)
            rfcsr = sf(rfcsr, RFCSR1_TX2_PD, 1)
        } else {
            if (txChainNum == 1) rfcsr = sf(rfcsr, RFCSR1_TX1_PD, 1)
            if (txChainNum == 1 || txChainNum == 2) rfcsr = sf(rfcsr, RFCSR1_TX2_PD, 1)
            if (rxChainNum == 1) rfcsr = sf(rfcsr, RFCSR1_RX1_PD, 1)
            if (rxChainNum == 1 || rxChainNum == 2) rfcsr = sf(rfcsr, RFCSR1_RX2_PD, 1)
        }
        rfW(1, rfcsr)

        rfcsr = rfR(23)
        rfcsr = sf(rfcsr, RFCSR23_FREQ_OFFSET, freqOffset)
        rfW(23, rfcsr)

        rfW(24, calibrationBw20)
        rfW(31, calibrationBw20)

        if (channel <= 14) {
            rfW(7, 0xd8)
            rfW(9, 0xc3)
            rfW(10, 0xf1)
            rfW(11, 0xb9)
            rfW(15, 0x53)
            rfcsr = sf(0x4c, RFCSR16_TXMIXER_GAIN, txmixerGain24g)
            rfW(16, rfcsr)
            rfW(17, 0x23)
            rfW(19, 0x93)
            rfW(20, 0xb3)
            rfW(25, 0x15)
            rfW(26, 0x85)
            rfW(27, 0x00)
            rfW(29, 0x9b)
        } else {
            rfcsr = rfR(7)
            rfcsr = sf(rfcsr, RFCSR7_BIT2, 1)
            rfcsr = sf(rfcsr, RFCSR7_BIT3, 0)
            rfcsr = sf(rfcsr, RFCSR7_BIT4, 1)
            rfcsr = sf(rfcsr, RFCSR7_BITS67, 0)
            rfW(7, rfcsr)
            rfW(9, 0xc0)
            rfW(10, 0xf1)
            rfW(11, 0x00)
            rfW(15, 0x43)
            rfcsr = sf(0x7a, RFCSR16_TXMIXER_GAIN, txmixerGain5g)
            rfW(16, rfcsr)
            rfW(17, 0x23)
            when {
                channel <= 64 -> { rfW(19, 0xb7); rfW(20, 0xf6); rfW(25, 0x3d) }
                channel <= 128 -> { rfW(19, 0x74); rfW(20, 0xf4); rfW(25, 0x01) }
                else -> { rfW(19, 0x72); rfW(20, 0xf3); rfW(25, 0x01) }
            }
            rfW(26, 0x87)
            rfW(27, 0x01)
            rfW(29, 0x9f)
        }

        var reg = rr(GPIO_CTRL)
        reg = sf(reg, GPIO_CTRL_DIR7, 0)
        reg = sf(reg, GPIO_CTRL_VAL7, channel <= 14)
        wr(GPIO_CTRL, reg)

        rfcsr = rfR(7)
        rfcsr = sf(rfcsr, RFCSR7_RF_TUNING, 1)
        rfW(7, rfcsr)
    }

    // ---------------- Gönderme (TX) ----------------

    private val txLock = Any()

    class TxStatus(val success: Boolean, val ackRequired: Boolean, val pid: Int, val raw: Int)

    /**
     * Bir 802.11 çerçevesi gönderir (rt2800usb_write_tx_desc + rt2800_write_tx_data).
     * 2.4 GHz'de CCK 1 Mbps, 5 GHz'de OFDM 6 Mbps kullanılır.
     * @param ack  Karşı taraftan ACK beklenir mi (unicast çerçeveler için true)
     */
    /**
     * @param fastRate true ise OFDM 54 Mbps (veri çerçeveleri); donanım iletim başarısız olursa
     *                 LG_FBK_CFG tablosuyla otomatik olarak daha düşük hızlara iner.
     */
    fun transmit(frame: ByteArray, ack: Boolean, pid: Int = 1, encryptWcid: Int = -1,
                 fastRate: Boolean = false, htMcs: Int = -1, shortGi: Boolean = false): Boolean {
        val txwiSize = 16
        // Donanım başlık 4 bayta hizalı değilse (QoS: 26) başlıkla veri arasına dolgu ister (REQUIRE_L2PAD)
        val hdrLen = if (frame.size >= 24 && ((frame[0].toInt() ushr 2) and 3) == 2) headerLength(frame) else 24
        val l2pad = if (frame.size > hdrLen) (-hdrLen) and 3 else 0
        val skbLen = 4 + txwiSize + frame.size + l2pad
        val padded = (skbLen + 3) and 3.inv()
        val buf = ByteArray(padded + 4)  // + 4 bayt USB sonu dolgusu

        // TXINFO
        var txinfo = 0
        txinfo = sf(txinfo, TXINFO_W0_USB_DMA_TX_PKT_LEN, padded - 4)
        // WIV=0: donanım CCMP başlığını IVEIV tablosundan kendisi ekler (şifreli gönderim)
        txinfo = sf(txinfo, TXINFO_W0_WIV, if (encryptWcid >= 0) 0 else 1)
        txinfo = sf(txinfo, TXINFO_W0_QSEL, 2)
        putLe32(buf, 0, txinfo)

        // TXWI word 0
        var w0 = 0
        if (htMcs >= 0) {
            w0 = sf(w0, TXWI_W0_TX_OP, 0)          // TXOP_HTTXOP (veri)
            w0 = sf(w0, TXWI_W0_MCS, htMcs)
            w0 = sf(w0, TXWI_W0_SHORT_GI, shortGi)
            w0 = sf(w0, TXWI_W0_PHYMODE, 2)        // HT mixed mode
        } else {
            val ofdm = fastRate || currentChannel > 14
            w0 = sf(w0, TXWI_W0_TX_OP, 3)          // TXOP_BACKOFF
            w0 = sf(w0, TXWI_W0_MCS, if (fastRate) 7 else 0)   // 54 Mbps OFDM | 1 Mbps CCK / 6 Mbps OFDM
            w0 = sf(w0, TXWI_W0_PHYMODE, if (ofdm) 1 else 0)
        }
        putLe32(buf, 4, w0)

        // TXWI word 1
        var w1 = 0
        w1 = sf(w1, TXWI_W1_ACK, ack)
        w1 = sf(w1, TXWI_W1_NSEQ, 1)               // sıra numarasını donanım üretsin
        w1 = sf(w1, TXWI_W1_WIRELESS_CLI_ID, if (encryptWcid >= 0) encryptWcid else 0)
        w1 = sf(w1, TXWI_W1_MPDU_TOTAL_BYTE_COUNT, frame.size)
        w1 = sf(w1, TXWI_W1_PACKETID_QUEUE, 0)     // QID_AC_VO
        w1 = sf(w1, TXWI_W1_PACKETID_ENTRY, pid and 3)
        putLe32(buf, 8, w1)
        // word 2, 3 = 0 (IV/EIV)

        System.arraycopy(frame, 0, buf, 4 + txwiSize, minOf(hdrLen, frame.size))
        if (frame.size > hdrLen)
            System.arraycopy(frame, hdrLen, buf, 4 + txwiSize + hdrLen + l2pad, frame.size - hdrLen)
        // Birden fazla iş parçacığı (VPN köprüsü, ARP, bakım) aynı anda gönderebilir
        // Uzun zaman aşımı: Android zaman aşımında aktarımı yarıda iptal eder, bu da
        // çipin TX akışını bozabilir (Linux TX aktarımlarını hiç iptal etmez)
        val n = synchronized(txLock) { conn.bulkTransfer(epOut, buf, buf.size, 3000) }
        return n == buf.size
    }

    // ---------------- Bağlantı ve donanım şifreleme ----------------

    /** rt2800lib: istasyonlar için WCID 33'ten başlar (WCID_START). */
    val apWcid = 33

    /** rt2800_config_intf: BSSID register'ı. */
    fun setBssid(bssid: ByteArray) {
        val b = bssid.map { it.toInt() and 0xff }
        wr(MAC_BSSID_DW0, b[0] or (b[1] shl 8) or (b[2] shl 16) or (b[3] shl 24))
        var dw1 = b[4] or (b[5] shl 8)
        dw1 = sf(dw1, MAC_BSSID_DW1_BSS_ID_MASK, 3)
        dw1 = sf(dw1, MAC_BSSID_DW1_BSS_BCN_NUM, 0)
        wr(MAC_BSSID_DW1, dw1)
    }

    /** rt2800_sta_add: router'ı WCID tablosuna ekler. */
    fun addStation(addr: ByteArray, wcid: Int) {
        wr(MAC_WCID_ATTRIBUTE_BASE + wcid * 4, 0)                       // delete_wcid_attr
        hw.multiWrite(MAC_WCID_BASE + wcid * 8, addr + byteArrayOf(0xff.toByte(), 0xff.toByte()), 0, 8)
        var reg = rr(MAC_WCID_ATTRIBUTE_BASE + wcid * 4)                // bssidx = 0
        reg = sf(reg, MAC_WCID_ATTRIBUTE_BSS_IDX, 0)
        reg = sf(reg, MAC_WCID_ATTRIBUTE_BSS_IDX_EXT, 0)
        wr(MAC_WCID_ATTRIBUTE_BASE + wcid * 4, reg)
    }

    /** rt2800_config_wcid_attr_cipher (SET_KEY, CIPHER_AES = 4). */
    private fun setWcidCipher(idx: Int, pairwise: Boolean, keyIdx: Int) {
        val cipher = 4
        var reg = rr(MAC_WCID_ATTRIBUTE_BASE + idx * 4)
        reg = sf(reg, MAC_WCID_ATTRIBUTE_KEYTAB, pairwise)
        reg = sf(reg, MAC_WCID_ATTRIBUTE_CIPHER, cipher and 0x7)
        reg = sf(reg, MAC_WCID_ATTRIBUTE_CIPHER_EXT, (cipher and 0x8) ushr 3)
        reg = sf(reg, MAC_WCID_ATTRIBUTE_RX_WIUDF, cipher)
        wr(MAC_WCID_ATTRIBUTE_BASE + idx * 4, reg)
        // IV/EIV kaydı: ExtIV biti (0x20) + anahtar no
        val iveiv = ByteArray(8)
        iveiv[3] = (0x20 or (keyIdx shl 6)).toByte()
        hw.multiWrite(MAC_IVEIV_TABLE_BASE + idx * 8, iveiv, 0, 8)
    }

    /** Önceki ağdan kalan grup anahtarlarını siler (açık ağa geçerken). */
    fun clearGroupKeys() {
        wr(SHARED_KEY_MODE_BASE, 0)
        for (i in 0 until 4) wr(MAC_WCID_ATTRIBUTE_BASE + i * 4, 0)
    }

    /** rt2800_config_pairwise_key: TK'yı router'ın WCID'sine yükler. */
    fun installPairwiseKey(tk: ByteArray) {
        val entry = ByteArray(32)
        System.arraycopy(tk, 0, entry, 0, 16)                // key[16] + tx_mic[8] + rx_mic[8] (CCMP'de 0)
        hw.multiWrite(PAIRWISE_KEY_TABLE_BASE + apWcid * 32, entry, 0, 32)
        setWcidCipher(apWcid, true, 0)
    }

    /** rt2800_config_shared_key: GTK'yı BSS0 / keyIdx yuvasına yükler. */
    fun installGroupKey(keyIdx: Int, gtk: ByteArray) {
        val hwIdx = keyIdx                                    // 4 * bssidx(0) + keyidx
        val entry = ByteArray(32)
        System.arraycopy(gtk, 0, entry, 0, minOf(16, gtk.size))
        hw.multiWrite(SHARED_KEY_TABLE_BASE + hwIdx * 32, entry, 0, 32)
        val shift = 4 * (hwIdx % 8)
        var reg = rr(SHARED_KEY_MODE_BASE + (hwIdx / 8) * 4)
        reg = (reg and (0x7 shl shift).inv()) or (4 shl shift)
        wr(SHARED_KEY_MODE_BASE + (hwIdx / 8) * 4, reg)
        // config_wcid(bcast_addr, hwIdx) + bssidx 0 + cipher
        hw.multiWrite(MAC_WCID_BASE + hwIdx * 8, ByteArray(8) { 0xff.toByte() }, 0, 8)
        var a = rr(MAC_WCID_ATTRIBUTE_BASE + hwIdx * 4)
        a = sf(a, MAC_WCID_ATTRIBUTE_BSS_IDX, 0)
        a = sf(a, MAC_WCID_ATTRIBUTE_BSS_IDX_EXT, 0)
        wr(MAC_WCID_ATTRIBUTE_BASE + hwIdx * 4, a)
        setWcidCipher(hwIdx, false, keyIdx)
    }

    /** TX sayaçları (okununca sıfırlanır): başarılı, tekrar gönderim, başarısız. */
    fun readTxCounters(): IntArray {
        val c0 = rr(TX_STA_CNT0)
        val c1 = rr(TX_STA_CNT1)
        return intArrayOf(gf(c1, TX_STA_CNT1_TX_SUCCESS), gf(c1, TX_STA_CNT1_TX_RETRANSMIT), gf(c0, TX_STA_CNT0_TX_FAIL_COUNT))
    }

    /** TX_STA_FIFO'daki tüm geçerli kayıtları okur. */
    fun readTxStatus(): List<TxStatus> {
        val out = ArrayList<TxStatus>()
        repeat(16) {
            val reg = rr(TX_STA_FIFO)
            if (gf(reg, TX_STA_FIFO_VALID) == 0) return out
            out.add(TxStatus(gf(reg, TX_STA_FIFO_TX_SUCCESS) != 0,
                gf(reg, TX_STA_FIFO_TX_ACK_REQUIRED) != 0,
                gf(reg, TX_STA_FIFO_PID_ENTRY), reg))
        }
        return out
    }

    private fun putLe32(b: ByteArray, o: Int, v: Int) {
        b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte()
        b[o + 2] = (v ushr 16).toByte(); b[o + 3] = (v ushr 24).toByte()
    }

    // ---------------- Alma (RX) ----------------

    class RxFrame(val data: ByteArray, val rssi: Int, val crcError: Boolean,
                  val decrypted: Boolean = false, val cipherError: Int = 0,
                  val phyMode: Int = 0, val mcs: Int = 0, val shortGi: Boolean = false)

    private val rxBuf = ByteArray(16384)

    /** Tek bir bulk IN aktarımını okur ve içindeki çerçeveleri döndürür. */
    fun receive(timeoutMs: Int): List<RxFrame> {
        val n = conn.bulkTransfer(epIn, rxBuf, rxBuf.size, timeoutMs)
        if (n <= 0) return emptyList()
        val out = ArrayList<RxFrame>()
        var pos = 0
        // RXINFO | RXWI | çerçeve | pad | RXD — (agregasyon kapalı ama yine de döngüyle oku)
        while (pos + 4 <= n) {
            val rxinfo = le32(rxBuf, pos)
            val pktLen = rxinfo and 0xffff
            if (pktLen == 0 || pos + 4 + pktLen + 4 > n) break
            val wiOff = pos + 4
            val w0 = le32(rxBuf, wiOff)
            val w1 = le32(rxBuf, wiOff + 4)
            val w2 = le32(rxBuf, wiOff + 8)
            val mpduLen = gf(w0, RXWI_W0_MPDU_TOTAL_BYTE_COUNT)
            val rxd = le32(rxBuf, pos + 4 + pktLen)
            val crcErr = gf(rxd, RXD_W0_CRC_ERROR) != 0
            val l2pad = gf(rxd, RXD_W0_L2PAD) != 0
            var frameOff = wiOff + 16
            var frame = rxBuf.copyOfRange(frameOff, minOf(frameOff + mpduLen, pos + 4 + pktLen))
            if (l2pad && frame.size > 24) {
                // Başlık 4 bayta hizalanmamışsa donanım 2 bayt dolgu ekler
                val hdrLen = headerLength(frame)
                if (hdrLen % 4 != 0 && frame.size >= hdrLen + 2) {
                    frame = frame.copyOfRange(0, hdrLen) + rxBuf.copyOfRange(frameOff + hdrLen + 2,
                        minOf(frameOff + mpduLen + 2, pos + 4 + pktLen))
                }
            }
            out.add(RxFrame(frame, agcToRssi(w2), crcErr,
                gf(rxd, RXD_W0_DECRYPTED) != 0, gf(rxd, RXD_W0_CIPHER_ERROR),
                gf(w1, RXWI_W1_PHYMODE), gf(w1, RXWI_W1_MCS), gf(w1, RXWI_W1_SHORT_GI) != 0))
            // Sonraki çerçeve 4 bayt hizalı
            pos += 4 + pktLen + 4
            pos = (pos + 3) and 3.inv()
        }
        return out
    }

    private fun headerLength(f: ByteArray): Int {
        val fc = (f[0].toInt() and 0xff) or ((f[1].toInt() and 0xff) shl 8)
        val type = (fc ushr 2) and 3
        val subtype = (fc ushr 4) and 0xf
        var len = 24
        if (type == 2) {
            if ((fc and 0x0300) == 0x0300) len += 6
            if ((subtype and 0x8) != 0) {
                len += 2
                // +HTC (Order biti): QoS veri çerçevesinde 4 baytlık HT Control alanı. Hesaba katılmazsa
                // donanımın eklediği hizalama dolgusu yanlış yerden silinir ve çerçeve bozulur.
                if ((fc and 0x8000) != 0) len += 4
            }
        } else if (type == 0 && (fc and 0x8000) != 0) len += 4
        return len
    }

    private fun agcToRssi(w2: Int): Int {
        val r0 = gf(w2, RXWI_W2_RSSI0).toByte().toInt()
        val r1 = gf(w2, RXWI_W2_RSSI1).toByte().toInt()
        val r2 = gf(w2, RXWI_W2_RSSI2).toByte().toInt()
        val o0: Int; val o1: Int; val o2: Int
        if (currentChannel <= 14) {
            o0 = gf(ee[EE_RSSI_BG], EEPROM_RSSI_BG_OFFSET0)
            o1 = gf(ee[EE_RSSI_BG], EEPROM_RSSI_BG_OFFSET1)
            o2 = gf(ee[EE_RSSI_BG2], EEPROM_RSSI_BG2_OFFSET2)
        } else {
            o0 = gf(ee[EE_RSSI_A], EEPROM_RSSI_A_OFFSET0)
            o1 = gf(ee[EE_RSSI_A], EEPROM_RSSI_A_OFFSET1)
            o2 = gf(ee[EE_RSSI_A2], EEPROM_RSSI_A2_OFFSET2)
        }
        val base = -12
        fun conv(r: Int, o: Int) = if (r != 0) (base - o - lnaGain - r).toByte().toInt() else -128
        return maxOf(conv(r0, o0), conv(r1, o1), conv(r2, o2))
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
}
