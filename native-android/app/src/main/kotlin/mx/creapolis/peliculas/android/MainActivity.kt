package mx.creapolis.peliculas.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import mx.creapolis.peliculas.android.ui.navigation.DeepLinkRouter
import mx.creapolis.peliculas.android.ui.root.RootScaffold
import mx.creapolis.peliculas.android.ui.theme.PeliculasTheme

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    installSplashScreen()
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    DeepLinkRouter.handle(intent?.data)
    val container = (application as PeliculasApp).container
    container.appUpdate.attach(this)
    setContent {
      CompositionLocalProvider(LocalAppContainer provides container) {
        PeliculasTheme {
          RootScaffold()
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    (application as PeliculasApp).container.appUpdate.attach(this)
  }

  override fun onDestroy() {
    (application as PeliculasApp).container.appUpdate.detach()
    super.onDestroy()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    DeepLinkRouter.handle(intent.data)
  }
}
