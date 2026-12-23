package br.carscan

/**
 * Sinais especificos da injecao do Renault Duster (servico 22, ECU 7E0 -> 7E8).
 * Fonte: OBDb/Renault-Duster - https://github.com/OBDb/Renault-Duster
 * Licenca dos dados: CC BY-SA 4.0 (OBDb / Clutch Engineering).
 */
data class RSig(
    val did: String, val name: String, val bix: Int, val len: Int,
    val mul: Double, val div: Double, val add: Double, val sign: Boolean, val unit: String
) {
    /** data = bytes depois de "62 DID DID". */
    fun decode(data: List<Int>): Double? {
        if ((bix + len + 7) / 8 > data.size) return null
        var raw = 0L
        for (i in 0 until len) {
            val bit = bix + i
            val b = (data[bit / 8] shr (7 - bit % 8)) and 1
            raw = (raw shl 1) or b.toLong()
        }
        if (sign && len < 64 && (raw and (1L shl (len - 1))) != 0L) raw -= (1L shl len)
        return raw * mul / div + add
    }
}

object RenaultDuster {
    const val TX = "7E0"
    const val RX = "7E8"

    /** DIDs mais relevantes para "gira e nao pega" com motor quente. */
    val CRANK_DIDS = listOf("2016", "2014", "2161", "2162", "281C", "2008", "FD8B")

    val SIGNALS: List<RSig> = listOf(
        RSig("2001", "Coolant temperature", 0, 16, 1.0, 10.0, -273.0, false, "°C"),
        RSig("2003", "Vehicle speed", 0, 16, 1.0, 100.0, 0.0, false, "km/h"),
        RSig("2004", "Engine torque", 0, 16, 1.0, 32.0, -400.0, false, "Nm"),
        RSig("2005", "Supply voltage, ECU", 0, 16, 1.0, 100.0, 0.0, false, "V"),
        RSig("2007", "Engine oil temperature, estimated", 0, 16, 1.0, 10.0, -273.0, false, "°C"),
        RSig("2008", "Fuel temperature", 0, 16, 1.0, 10.0, -273.0, false, "°C"),
        RSig("200B", "Accelerator pedal potentiometer voltage, track 1", 0, 16, 1.0, 1000.0, 0.0, false, "V"),
        RSig("200C", "Accelerator pedal potentiometer voltage, track 2", 0, 16, 1.0, 1000.0, 0.0, false, "V"),
        RSig("200D", "Refrigerant pressure sensor voltage", 0, 16, 1.0, 100.0, 0.0, false, "V"),
        RSig("200E", "Post-ignition status", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("200F", "Braking detected multiplex signal", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2010", "Motor status", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2014", "Camshaft top dead center synchronization", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2016", "Crankshaft synchronization", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("201E", "A/C compressor", 7, 1, 1.0, 1.0, 0.0, false, "(0/1)"),
        RSig("2021", "Sensor feed voltage 1", 0, 16, 1.0, 1000.0, 0.0, false, "V"),
        RSig("2022", "Sensor feed voltage 2", 0, 16, 1.0, 1000.0, 0.0, false, "V"),
        RSig("2025", "Brake pedal", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2026", "Brake contact, wired", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2028", "Diagnostic light request", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("202E", "Accelerator pedal position", 0, 16, 1.0, 800.0, 0.0, false, "%"),
        RSig("2030", "Inlet camshaft dephaser set point", 0, 16, 1.0, 50.0, 0.0, false, "°"),
        RSig("2031", "Inlet camshaft dephasing", 0, 16, 1.0, 50.0, 0.0, false, "°"),
        RSig("2033", "Inlet camshaft dephaser control OCR", 0, 16, 1.0, 100.0, 0.0, false, "%"),
        RSig("2036", "Accelerator pedal detection blocked", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2047", "First start", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("204A", "Fan high speed request", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2057", "Alternator power", 0, 16, 10.0, 1.0, 0.0, false, "W"),
        RSig("2059", "Clutch start-of-travel switch", 7, 1, 1.0, 1.0, 0.0, false, "(0/1)"),
        RSig("206A", "Brake contact duration 1", 0, 16, 1.0, 1.0, 0.0, false, "seconds"),
        RSig("206B", "Brake contact duration 2", 0, 16, 1.0, 1.0, 0.0, false, "seconds"),
        RSig("206D", "Clutch contact wire connection", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2099", "Alternator load", 0, 8, 100.0, 255.0, 0.0, false, "%"),
        RSig("209A", "Idle adaptive correction", 0, 16, 1.0, 32.0, -1024.0, true, "Nm"),
        RSig("20DC", "With swirl flap", 7, 1, 1.0, 1.0, 0.0, false, "(0/1)"),
        RSig("210E", "Engine rotation count", 0, 32, 1.0, 1000000.0, 0.0, false, ""),
        RSig("2156", "Torquemeter value, programmed", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("215B", "Flywheel target programming", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("215D", "Torquemeter correction, adaptive", 0, 16, 1.0, 1.0, -32768.0, false, ""),
        RSig("2161", "Top dead center sensor signal", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2162", "Crankshaft sync loss counter", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("218D", "Heating resistors active count", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("222A", "Refrigerant pressure", 0, 16, 1.0, 10.0, 0.0, false, "bar"),
        RSig("222D", "Clutch pedal switch", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2241", "Inlet camshaft dephaser solenoid programming", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2246", "Idle regulation integral correction", 0, 16, 1.0, 32.0, -1024.0, true, "Nm"),
        RSig("2401", "Boost pressure", 0, 16, 1.0, 1000.0, 0.0, false, "bar"),
        RSig("240B", "Manifold pressure", 0, 16, 1.0, 10.0, 0.0, false, "kPa"),
        RSig("2414", "Throttle position, reference", 0, 16, 1.0, 20.0, 0.0, false, "%"),
        RSig("2415", "Throttle position, track 1", 0, 16, 1.0, 20.0, 0.0, false, "%"),
        RSig("2416", "Throttle position, track 2", 0, 16, 1.0, 20.0, 0.0, false, "%"),
        RSig("2418", "Throttle voltage, track 1", 0, 16, 1.0, 1000.0, 0.0, false, "V"),
        RSig("2419", "Throttle voltage, track 2", 0, 16, 1.0, 1000.0, 0.0, false, "V"),
        RSig("242F", "Throttle position, measured", 0, 16, 1.0, 20.0, 0.0, false, "%"),
        RSig("243F", "Inlet air temperature", 0, 16, 1.0, 10.0, -273.0, false, "°C"),
        RSig("2449", "O2 sensor voltage, upstream", 0, 16, 1.0, 1.0, 0.0, false, "mV"),
        RSig("244A", "O2 sensor voltage, downstream", 0, 16, 1.0, 1.0, 0.0, false, "mV"),
        RSig("244B", "O2 sensor heating resistance, upstream", 0, 8, 100.0, 255.0, 0.0, false, "ohm"),
        RSig("244C", "O2 sensor heating resistance, downstream", 0, 8, 100.0, 255.0, 0.0, false, "ohm"),
        RSig("2457", "Throttle low stop, programmed", 0, 16, 1.0, 20.0, 0.0, false, "%"),
        RSig("245D", "Throttle limits programming", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2493", "Test result 1", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2494", "Test result 2", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("24C4", "O2 sensor heating delay, upstream", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("24C9", "Throttle safe mode value, programmed", 0, 16, 1.0, 20.0, 0.0, false, "%"),
        RSig("24D7", "Manifold pressure, linearised", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("2807", "Ignition timing advance", 0, 8, 1.0, 1.0, 0.0, false, "°"),
        RSig("281B", "Fuel level, low", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("281C", "Fuel pump control circuit", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2822", "Canister bleed solenoid valve RCO", 0, 16, 100.0, 65535.0, 0.0, false, "%"),
        RSig("2841", "Cylinder 1 misfire counter", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("2842", "Cylinder 2 misfire counter", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("2843", "Cylinder 3 misfire counter", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("2844", "Cylinder 4 misfire counter", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("2847", "Cylinder 1 knock", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("2848", "Cylinder 2 knock", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("2849", "Cylinder 3 knock", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("284A", "Cylinder 4 knock", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("284D", "Knock signal, average", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("284E", "Richness correction", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2850", "Richness correction, operating", 0, 16, 1.0, 1.0, 0.0, false, "%"),
        RSig("2851", "Richness regulation gain", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2852", "Richness regulation offset", 0, 8, 1.0, 1000.0, 0.0, false, "ms"),
        RSig("2873", "Richness, adaptive operating", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("2874", "Misfire counter, total", 0, 16, 1.0, 1.0, 0.0, false, ""),
        RSig("2881", "Fuel tank level, estimated", 0, 16, 100.0, 65535.0, 0.0, false, "%"),
        RSig("28B1", "Fuel temperature", 0, 16, 1.0, 10.0, -273.0, false, "°C"),
        RSig("2C03", "Gearbox ratio, target", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2C04", "Gearbox ratio", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("F423", "Liquefied petroleum gas pressure", 0, 16, 1.0, 10.0, 0.0, false, "bar"),
        RSig("FD81", "Manifold pressure sensor voltage", 0, 16, 1.0, 4096.0, 0.0, false, "V"),
        RSig("FD83", "Air inlet temperature sensor voltage", 0, 16, 1.0, 4096.0, 0.0, false, "V"),
        RSig("FD8B", "Coolant temperature sensor voltage", 0, 16, 1.0, 4096.0, 0.0, false, "V"),

        // Candidatos de bases de outros Renault/Dacia (OBDb/Dacia, OBDb/Renault, CC BY-SA 4.0) que usam a mesma numeracao:
        // so entram se a central responder, e o significado nela nao foi confirmado
        RSig("202D", "Engine immobiliser (a confirmar)", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2048", "Starting (a confirmar)", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2804", "Injection duration (a confirmar)", 0, 24, 4.0, 1.0, 0.0, false, ""),
        RSig("2862", "Fuel pump priming complete (a confirmar)", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2882", "Fuel pump relay (a confirmar)", 7, 1, 1.0, 1.0, 0.0, false, "(0/1)"),
        RSig("2885", "Fuel pump priming complete, flag (a confirmar)", 7, 1, 1.0, 1.0, 0.0, false, "(0/1)"),
        RSig("2887", "Fuel pump PWM control (a confirmar)", 0, 16, 1.0, 100.0, 0.0, false, "%"),
        RSig("FDE5", "+ after ignition (a confirmar)", 0, 8, 1.0, 1.0, 0.0, false, ""),
        RSig("2023", "Sensor feed voltage 3 (a confirmar)", 0, 16, 1.0, 1000.0, 0.0, false, "V"),
    )

    val BY_DID: Map<String, List<RSig>> = SIGNALS.groupBy { it.did }
}
