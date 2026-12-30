package com.example

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle
import android.util.Log

/**
 * Handles Android 9+ (API 28+) Device Owner Provisioning lifecycle callbacks:
 * 1. ACTION_GET_PROVISIONING_MODE: Returns PROVISIONING_MODE_FULLY_MANAGED_DEVICE so SetupWizard
 *    provisions SentinelX as fully managed Device Owner.
 * 2. ACTION_ADMIN_POLICY_COMPLIANCE: Enforces initial baseline security policy and transitions
 *    to the main login/pairing screen.
 */
class ProvisioningComplianceActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent?.action
        Log.i(TAG, "ProvisioningComplianceActivity received intent action: $action")

        if (action == DevicePolicyManager.ACTION_GET_PROVISIONING_MODE) {
            val resultIntent = Intent().apply {
                putExtra(
                    DevicePolicyManager.EXTRA_PROVISIONING_MODE,
                    DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE
                )
            }
            setResult(RESULT_OK, resultIntent)
            finish()
            return
        }

        if (action == DevicePolicyManager.ACTION_ADMIN_POLICY_COMPLIANCE) {
            // Reconcile and apply initial DPC baseline state
            try {
                com.example.util.PolicyEnforcementManager.setPolicyState(
                    this,
                    com.example.util.SecurityPolicyState.ENROLLED,
                    "Device Owner provisioning completed via Setup Wizard"
                )
                com.example.util.PolicyEnforcementManager.reconcilePolicyOnBoot(this)
            } catch (e: Exception) {
                Log.e(TAG, "Failed applying baseline policy compliance", e)
            }

            setResult(RESULT_OK)
            // Navigate directly to MainActivity (Auth / Pairing flow)
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(launchIntent)
            finish()
            return
        }

        setResult(RESULT_OK)
        finish()
    }

    companion object {
        private const val TAG = "ProvisioningCompliance"
    }
}
