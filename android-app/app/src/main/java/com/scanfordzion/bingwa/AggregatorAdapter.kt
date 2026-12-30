package com.scanfordzion.bingwa

import android.util.Log

/**
 * Disabled-by-default Route B aggregator fulfillment adapter hook for future testing.
 * Keeps secrets and endpoint URLs out of source code — supply strictly via build/env config.
 */
data class AggregatorResult(
    val ok: Boolean,
    val reference: String? = null,
    val error: String? = null
)

object AggregatorAdapter {

    /**
     * Disabled by default (`enabled = BuildConfig.ROUTE_B_ENABLED_DEFAULT`, which is `false`).
     * Only executes when an operator explicitly enables Route B and provides an HTTPS endpoint.
     */
    fun fulfillWithAggregator(
        order: LocalOrder,
        enabled: Boolean = BuildConfig.ROUTE_B_ENABLED_DEFAULT,
        endpointUrl: String = BuildConfig.AGGREGATOR_ROUTE_B_URL
    ): AggregatorResult {
        if (!enabled) {
            return AggregatorResult(ok = false, error = "Route B aggregator hook is disabled by default.")
        }
        if (!endpointUrl.startsWith("https://")) {
            return AggregatorResult(ok = false, error = "Aggregator endpoint must use HTTPS.")
        }
        Log.i("AggregatorAdapter", "Route B hook stub invoked for TransID=${order.transId}")
        return AggregatorResult(ok = false, error = "Route B provider contract not yet activated.")
    }
}
