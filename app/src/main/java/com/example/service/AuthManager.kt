package com.example.service

import android.content.Context
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser

class AuthManager(@Suppress("UNUSED_PARAMETER") private val context: Context) {

    private val TAG = "AuthManager"

    fun getCurrentUser(): FirebaseUser? {
        return try {
            FirebaseAuth.getInstance().currentUser
        } catch (e: Exception) {
            Log.w(TAG, "Firebase Auth unavailable: ${e.message}")
            null
        }
    }

    fun getCurrentUserUid(): String {
        return getCurrentUser()?.uid ?: ""
    }
}
