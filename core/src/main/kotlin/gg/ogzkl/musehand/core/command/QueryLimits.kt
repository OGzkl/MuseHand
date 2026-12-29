package gg.ogzkl.musehand.core.command

/** Shared by tool descriptions and validation. Keep legacy 100 ms waits valid. */
internal object QueryLimits {
    val waitMs = 100..15000
    val listMs = 500..20000
}
