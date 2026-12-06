package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.auth.AuthRepository
import com.example.auth.authStateFlow
import com.example.data.SessionKeyStore
import com.example.data.SmsBridgeRepository
import com.example.sync.SmsSyncService
import com.example.ui.AuthScreen
import com.example.ui.AuthViewModel
import com.example.ui.SmsBridgeScreen
import com.example.ui.SmsBridgeViewModel
import com.example.ui.theme.SmsBridgeTheme
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    installCrashCapture()
    enableEdgeToEdge()

    val prefs = getSharedPreferences(CRASH_PREFS, MODE_PRIVATE)
    val previousCrash = intent.getStringExtra(EXTRA_CRASH_DETAILS)
      ?: prefs.getString(KEY_PENDING_CRASH, null)?.also {
        prefs.edit().remove(KEY_PENDING_CRASH).apply()
      }

    val firebaseSetup = runCatching {
      if (FirebaseApp.getApps(applicationContext).isEmpty()) {
        FirebaseApp.initializeApp(applicationContext)
      }
      check(FirebaseApp.getApps(applicationContext).isNotEmpty()) {
        "Firebase configuration (google-services.json) is missing in this APK build."
      }
      val auth = Firebase.auth
      val databaseId = getString(R.string.firestore_database_id)
      val db = FirebaseFirestore.getInstance(databaseId)
      auth to db
    }

    setContent {
      SmsBridgeTheme {
        var dismissedCrash by remember { mutableStateOf(false) }
        val startupException = firebaseSetup.exceptionOrNull()
        val errorToDisplay = when {
          !previousCrash.isNullOrBlank() && !dismissedCrash -> previousCrash
          startupException != null -> formatThrowable(startupException)
          else -> null
        }

        if (errorToDisplay != null) {
          StartupDiagnosticScreen(
            errorText = errorToDisplay,
            canContinue = startupException == null,
            onContinue = { dismissedCrash = true },
          )
        } else {
          val (auth, db) = firebaseSetup.getOrThrow()
          AppContent(auth = auth, db = db)
        }
      }
    }
  }

  private fun installCrashCapture() {
    val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      try {
        Log.e(TAG, "Uncaught exception on ${thread.name}", throwable)
        val prefs = applicationContext.getSharedPreferences(CRASH_PREFS, MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastCrashTime = prefs.getLong(KEY_LAST_CRASH_MS, 0L)
        val formatted = formatThrowable(throwable)
        prefs.edit()
          .putString(KEY_PENDING_CRASH, formatted)
          .putLong(KEY_LAST_CRASH_MS, now)
          .apply()

        if (now - lastCrashTime > 4_000L) {
          val restartIntent = Intent(applicationContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(EXTRA_CRASH_DETAILS, formatted)
          }
          applicationContext.startActivity(restartIntent)
          android.os.Process.killProcess(android.os.Process.myPid())
          return@setDefaultUncaughtExceptionHandler
        }
      } catch (_: Exception) {
      }
      previousHandler?.uncaughtException(thread, throwable)
    }
  }

  private fun formatThrowable(t: Throwable): String {
    val message = t.localizedMessage ?: t::class.java.simpleName
    val trace = t.stackTraceToString().take(1500)
    return "${t::class.java.name}: $message\n\n$trace"
  }

  private companion object {
    const val TAG = "MainActivity"
    const val CRASH_PREFS = "sms_bridge_crash_guard"
    const val KEY_PENDING_CRASH = "pending_crash"
    const val KEY_LAST_CRASH_MS = "last_crash_ms"
    const val EXTRA_CRASH_DETAILS = "extra_crash_details"
  }
}

@Composable
private fun StartupDiagnosticScreen(
  errorText: String,
  canContinue: Boolean,
  onContinue: () -> Unit,
) {
  val context = LocalContext.current
  var copied by remember { mutableStateOf(false) }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .windowInsetsPadding(WindowInsets.safeDrawing)
      .padding(20.dp),
    contentAlignment = Alignment.Center,
  ) {
    Surface(
      shape = MaterialTheme.shapes.large,
      color = MaterialTheme.colorScheme.surface,
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
      modifier = Modifier.fillMaxWidth(),
    ) {
      Column(
        modifier = Modifier
          .padding(20.dp)
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = "Startup Error Details",
          style = MaterialTheme.typography.titleLarge,
          color = MaterialTheme.colorScheme.error,
        )
        Text(
          text = "Please take a screenshot of this message and share it so we can fix it immediately.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
          color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
          shape = MaterialTheme.shapes.small,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(
            text = errorText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.padding(12.dp),
          )
        }
        Button(
          onClick = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("Error", errorText))
            copied = true
          },
          modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
        ) {
          Text(if (copied) "Copied Error" else "Copy Error Details")
        }
        if (canContinue) {
          OutlinedButton(
            onClick = onContinue,
            modifier = Modifier
              .fillMaxWidth()
              .height(48.dp),
          ) {
            Text("Try Opening App Again")
          }
        }
      }
    }
  }
}

@Composable
fun AppContent(
  auth: FirebaseAuth,
  db: FirebaseFirestore,
) {
  val context = LocalContext.current
  val currentUser by auth.authStateFlow()
    .collectAsStateWithLifecycle(initialValue = auth.currentUser)

  val authViewModel: AuthViewModel = viewModel(
    factory = viewModelFactory {
      initializer {
        val app = checkNotNull(this[APPLICATION_KEY]) {
          "APPLICATION_KEY missing from CreationExtras"
        }
        AuthViewModel(
          authRepository = AuthRepository(db, auth),
          smsBridgeRepository = SmsBridgeRepository(db, auth),
          sessionKeyStore = SessionKeyStore(app),
        )
      }
    },
  )
  val authUiState by authViewModel.uiState.collectAsStateWithLifecycle()

  val user = currentUser
  if (user == null || authUiState.isAuthSetupInProgress) {
    AuthScreen(viewModel = authViewModel)
  } else {
    val uid = user.uid
    key(uid) {
      val smsBridgeViewModel: SmsBridgeViewModel = viewModel(
        key = uid,
        factory = viewModelFactory {
          initializer {
            val app = checkNotNull(this[APPLICATION_KEY]) {
              "APPLICATION_KEY missing from CreationExtras"
            }
            SmsBridgeViewModel(
              repository = SmsBridgeRepository(db, auth),
              sessionKeyStore = SessionKeyStore(app),
              currentUserId = uid,
            )
          }
        },
      )
      SmsBridgeScreen(
        viewModel = smsBridgeViewModel,
        onSignOut = {
          SmsSyncService.stop(context)
          authViewModel.signOut(uid)
        },
      )
    }
  }
}
