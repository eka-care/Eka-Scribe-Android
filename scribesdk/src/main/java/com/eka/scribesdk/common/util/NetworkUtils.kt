package com.eka.scribesdk.common.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * An HTTP error that can go away by itself: the server is down or busy, or the login has to be
 * refreshed. Any other 4xx is the server refusing the request.
 */
internal fun isTemporaryError(code: Int?): Boolean =
    code == null || code >= 500 || code == 401 || code == 408 || code == 429

/** True when the phone has a network that can reach the internet. */
internal fun isNetworkAvailable(context: Context): Boolean {
    val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    val network = connectivityManager.activeNetwork ?: return false
    val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}
