package fi.nikosavola.wearforankidroid.wear.server

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import fi.nikosavola.wearforankidroid.wear.R

/** From Android 17 on, an app has to be allowed to reach the home network. */
internal fun Context.mayUseHomeNetwork(): Boolean =
  Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
    ContextCompat.checkSelfPermission(this, ACCESS_LOCAL_NETWORK) == PERMISSION_GRANTED

@StringRes
internal fun Context.serverUnreachableText(): Int =
  if (mayUseHomeNetwork()) R.string.server_unreachable else R.string.home_server_unreachable
