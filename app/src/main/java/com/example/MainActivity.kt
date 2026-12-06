package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalContext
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
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      SmsBridgeTheme {
        AppContent()
      }
    }
  }
}

@Composable
fun AppContent() {
  val context = LocalContext.current
  val auth = Firebase.auth
  val currentUser by auth.authStateFlow()
    .collectAsStateWithLifecycle(initialValue = auth.currentUser)

  val authViewModel: AuthViewModel = viewModel(
    factory = viewModelFactory {
      initializer {
        val app = checkNotNull(this[APPLICATION_KEY]) {
          "APPLICATION_KEY missing from CreationExtras"
        }
        val databaseId = app.getString(R.string.firestore_database_id)
        val db = FirebaseFirestore.getInstance(databaseId)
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
            val databaseId = app.getString(R.string.firestore_database_id)
            val db = FirebaseFirestore.getInstance(databaseId)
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
