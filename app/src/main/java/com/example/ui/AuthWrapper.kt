package com.example.ui

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.example.ui.screens.LoginScreen
import com.google.firebase.auth.FirebaseAuth

@Composable
fun AuthWrapper(
    content: @Composable () -> Unit
) {
    fun checkAuthStatus(): Boolean {
        return try {
            FirebaseAuth.getInstance().currentUser != null
        } catch (e: Throwable) {
            false
        }
    }

    var isUserLoggedIn by remember { 
        mutableStateOf(checkAuthStatus()) 
    }

    DisposableEffect(Unit) {
        val auth = try { FirebaseAuth.getInstance() } catch (e: Exception) { null }
        val listener = FirebaseAuth.AuthStateListener { fbAuth ->
            isUserLoggedIn = fbAuth.currentUser != null
        }
        auth?.addAuthStateListener(listener)
        onDispose {
            auth?.removeAuthStateListener(listener)
        }
    }

    if (isUserLoggedIn) {
        content()
    } else {
        LoginScreen(
            onLoginSuccess = {
                isUserLoggedIn = true
            }
        )
    }
}
