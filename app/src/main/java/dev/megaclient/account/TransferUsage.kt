package dev.megaclient.account

import dev.megaclient.sdk.SdkGateway

/**
 * How much transfer quota the account has used. Downloads, streaming and full-quality photos all
 * count. Paid accounts have an allowance ([max] > 0); free accounts don't, and MEGA instead limits
 * what was transferred in the last [recentHours] hours ([recentBytes]).
 */
data class TransferUsage(
    val used: Long,
    val max: Long,
    val recentBytes: Long,
    val recentHours: Int,
)

suspend fun SdkGateway.transferUsage(): TransferUsage = request(
    start = { getSpecificAccountDetails(false, true, false, it) },
) { request ->
    val details = request.megaAccountDetails
    TransferUsage(
        used = details?.transferUsed ?: 0,
        max = details?.transferMax ?: 0,
        recentBytes = details?.temporalBandwidth ?: 0,
        recentHours = details?.temporalBandwidthInterval ?: 0,
    )
}
