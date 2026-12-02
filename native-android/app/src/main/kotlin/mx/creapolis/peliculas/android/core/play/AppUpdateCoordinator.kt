package mx.creapolis.peliculas.android.core.play

import android.app.Activity
import android.content.Context
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mx.creapolis.peliculas.android.BuildConfig

/**
 * Actualización flexible con Google Play In-App Updates.
 * - En debug o dispositivos sin Play Store no hace nada (sin errores visibles).
 * - Cuando la actualización termina de descargarse, expone [updateReady] para
 *   mostrar un Snackbar discreto con acción "Reiniciar".
 */
class AppUpdateCoordinator(context: Context) {

  private val manager: AppUpdateManager? = runCatching {
    AppUpdateManagerFactory.create(context.applicationContext)
  }.getOrNull()

  private val _updateReady = MutableStateFlow(false)
  val updateReady: StateFlow<Boolean> = _updateReady.asStateFlow()

  private var checkedThisProcess = false

  private val listener = InstallStateUpdatedListener { state ->
    if (state.installStatus() == InstallStatus.DOWNLOADED) {
      _updateReady.value = true
    }
  }

  fun attach(activity: Activity) {
    if (BuildConfig.DEBUG) return
    val mgr = manager ?: return
    runCatching { mgr.registerListener(listener) }
    runCatching {
      mgr.appUpdateInfo.addOnSuccessListener { info ->
        if (info.installStatus() == InstallStatus.DOWNLOADED) {
          _updateReady.value = true
          return@addOnSuccessListener
        }
        if (!checkedThisProcess &&
          info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
          info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)
        ) {
          checkedThisProcess = true
          runCatching {
            mgr.startUpdateFlowForResult(
              info,
              activity,
              AppUpdateOptions.defaultOptions(AppUpdateType.FLEXIBLE),
              REQUEST_CODE,
            )
          }
        }
      }
    }
  }

  fun detach() {
    val mgr = manager ?: return
    runCatching { mgr.unregisterListener(listener) }
  }

  fun completeUpdate() {
    _updateReady.value = false
    runCatching { manager?.completeUpdate() }
  }

  fun dismissBanner() {
    _updateReady.value = false
  }

  companion object {
    const val REQUEST_CODE = 4091
  }
}
