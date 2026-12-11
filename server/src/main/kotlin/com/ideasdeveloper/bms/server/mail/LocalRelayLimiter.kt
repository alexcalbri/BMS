package com.ideasdeveloper.bms.server.mail

// Limites de envio del rele local (tercer nivel): por empresa, del sistema (contrasenas, 2FA, avisos de seguridad de cuentas del servidor
// y prueba del servidor) y del servidor entero, en una hora y en un dia. El sistema tiene su propia cuota y el global le reserva un
// margen: las empresas, todas juntas, solo pueden usar `global - reserva`, asi que abusar de una empresa no bloquea a las demas ni al sistema.
// Solo cuenta los envios por el rele local; el SMTP de la empresa o del servidor no pasa por aqui. En memoria: se pierden
// al reiniciar, y el tope duro lo pone Postfix. El limite es por empresa, nunca por modulo.
class LocalRelayLimiter(
    private val companyHour: Int = 30,
    private val companyDay: Int = 150,
    private val globalHour: Int = 300,
    private val globalDay: Int = 1500,
    private val systemHour: Int = 200,
    private val systemDay: Int = 1000,
    private val reserveHour: Int = 100,
    private val reserveDay: Int = 300,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val perKey = HashMap<String, ArrayDeque<Long>>()

    // Todos los envios de empresas juntos (sin el sistema) y todos los envios.
    private val companies = ArrayDeque<Long>()
    private val all = ArrayDeque<Long>()

    /** Cuenta un envio de [key] ([SystemKey] = el sistema) y devuelve true, o devuelve false (sin contar) si ese envio pasaria algun limite. */
    @Synchronized
    fun tryAcquire(key: String): Boolean {
        val now = clock()
        prune(all, now)
        prune(companies, now)
        val own = perKey.getOrPut(key) { ArrayDeque() }.also { prune(it, now) }
        if (perKey.size > MaxKeys) perKey.entries.removeIf { it.key != key && it.value.isEmpty() }
        val system = key == SystemKey
        if (exceeds(all, now, globalHour, globalDay)) return false
        if (system) {
            if (exceeds(own, now, systemHour, systemDay)) return false
        } else {
            if (exceeds(own, now, companyHour, companyDay)) return false
            // Las empresas, juntas, dejan libre la reserva del sistema.
            if (exceeds(companies, now, globalHour - reserveHour, globalDay - reserveDay)) return false
            companies.addLast(now)
        }
        own.addLast(now)
        all.addLast(now)
        return true
    }

    /** Devuelve la plaza del ultimo envio de [key] cuando no llego a intentarse (p. ej. una direccion mal escrita). */
    @Synchronized
    fun giveBack(key: String) {
        val stamp = perKey[key]?.removeLastOrNull() ?: return
        all.lastIndexOf(stamp).takeIf { it >= 0 }?.let { all.removeAt(it) }
        if (key != SystemKey) companies.lastIndexOf(stamp).takeIf { it >= 0 }?.let { companies.removeAt(it) }
    }

    private fun exceeds(times: ArrayDeque<Long>, now: Long, hour: Int, day: Int): Boolean =
        times.size >= day || times.count { now - it < Hour } >= hour

    private fun prune(times: ArrayDeque<Long>, now: Long) {
        while (times.isNotEmpty() && now - times.first() >= Day) times.removeFirst()
    }

    companion object {
        /** Clave de los envios del propio servidor (cuentas de nivel servidor y prueba del correo); ninguna base de empresa se llama asi. */
        const val SystemKey = "system"
        private const val Hour = 3_600_000L
        private const val Day = 24 * Hour
        private const val MaxKeys = 10_000

        /**
         * `MAIL_LOCAL_LIMITS`: "empresa/hora,empresa/dia,global/hora,global/dia,sistema/hora,sistema/dia,reserva/hora,reserva/dia"
         * (por defecto 30,150,300,1500,200,1000,100,300). Con solo los cuatro primeros, el sistema queda por defecto y la reserva es la de por defecto o, si es menor, un tercio del global.
         * Vacio, mal escrito o con una reserva que no cabe en el global = valores por defecto.
         */
        fun parse(value: String?, clock: () -> Long = System::currentTimeMillis): LocalRelayLimiter {
            val numbers = value?.split(',')?.map { it.trim().toIntOrNull() }.orEmpty()
            if (numbers.size != 4 && numbers.size != 8) return LocalRelayLimiter(clock = clock)
            if (numbers.any { it == null || it < 1 }) return LocalRelayLimiter(clock = clock)
            val n = numbers.map { it!! }
            val defaults = LocalRelayLimiter()
            val system = n.getOrNull(4) ?: defaults.systemHour
            val systemDay = n.getOrNull(5) ?: defaults.systemDay
            val reserveHour = n.getOrNull(6) ?: minOf(defaults.reserveHour, n[2] / 3)
            val reserveDay = n.getOrNull(7) ?: minOf(defaults.reserveDay, n[3] / 3)
            if (reserveHour >= n[2] || reserveDay >= n[3]) return LocalRelayLimiter(clock = clock)
            return LocalRelayLimiter(n[0], n[1], n[2], n[3], system, systemDay, reserveHour, reserveDay, clock)
        }
    }
}
