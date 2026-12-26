package com.erannave.tailscaleswitcher

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity() {

    private lateinit var serviceStatusText: TextView
    private lateinit var account1LabelInput: TextInputEditText
    private lateinit var account1MatchInput: TextInputEditText
    private lateinit var account2LabelInput: TextInputEditText
    private lateinit var account2MatchInput: TextInputEditText
    private lateinit var saveButton: MaterialButton
    private lateinit var accessibilityButton: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootContainer: View = findViewById(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        serviceStatusText = findViewById(R.id.serviceStatusText)
        account1LabelInput = findViewById(R.id.account1LabelInput)
        account1MatchInput = findViewById(R.id.account1MatchInput)
        account2LabelInput = findViewById(R.id.account2LabelInput)
        account2MatchInput = findViewById(R.id.account2MatchInput)
        saveButton = findViewById(R.id.saveButton)
        accessibilityButton = findViewById(R.id.accessibilityButton)

        loadSavedValues()

        saveButton.setOnClickListener {
            saveAndRefreshWidget()
        }

        accessibilityButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    override fun onResume() {
        super.onResume()
        updateServiceStatus()
    }

    private fun loadSavedValues() {
        val slot1 = SwitcherPrefs.getSlot(this, 1)
        val slot2 = SwitcherPrefs.getSlot(this, 2)

        account1LabelInput.setText(slot1.label)
        account1MatchInput.setText(slot1.matchText)
        account2LabelInput.setText(slot2.label)
        account2MatchInput.setText(slot2.matchText)
    }

    private fun saveAndRefreshWidget() {
        val label1 = account1LabelInput.text?.toString().orEmpty()
        val match1 = account1MatchInput.text?.toString().orEmpty()
        val label2 = account2LabelInput.text?.toString().orEmpty()
        val match2 = account2MatchInput.text?.toString().orEmpty()

        SwitcherPrefs.saveAccounts(
            context = this,
            label1 = label1,
            match1 = match1,
            label2 = label2,
            match2 = match2,
        )

        TailscaleWidgetProvider.updateAllWidgets(this)

        Toast.makeText(this, R.string.saved_toast, Toast.LENGTH_SHORT).show()
    }

    private fun updateServiceStatus() {
        val enabled = SwitcherPrefs.isAccessibilityServiceEnabled(this)
        if (enabled) {
            serviceStatusText.setText(R.string.service_status_enabled)
            serviceStatusText.setTextColor(ContextCompat.getColor(this, R.color.status_enabled))
            serviceStatusText.setBackgroundResource(R.drawable.status_badge_enabled)
        } else {
            serviceStatusText.setText(R.string.service_status_disabled)
            serviceStatusText.setTextColor(ContextCompat.getColor(this, R.color.status_disabled))
            serviceStatusText.setBackgroundResource(R.drawable.status_badge_disabled)
        }
    }
}
