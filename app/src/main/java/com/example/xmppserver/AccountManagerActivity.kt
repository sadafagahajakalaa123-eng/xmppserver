package com.example.xmppserver

import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class AccountManagerActivity : AppCompatActivity() {

    private lateinit var accountStore: AccountStore
    private lateinit var accountsListText: TextView
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var saveButton: Button
    private lateinit var deleteButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        accountStore = AccountStore(applicationContext)
        setContentView(buildUi())

        saveButton.setOnClickListener {
            val username = usernameInput.text?.toString().orEmpty()
            val password = passwordInput.text?.toString().orEmpty()
            try {
                val savedAs = accountStore.addOrUpdateAccount(username, password)
                toast("Saved: $savedAs@localhost")
                passwordInput.text?.clear()
                refreshAccountsList()
            } catch (e: IllegalArgumentException) {
                toast(e.message ?: "Invalid input")
            }
        }

        deleteButton.setOnClickListener {
            val username = usernameInput.text?.toString().orEmpty()
            val removed = accountStore.deleteAccount(username)
            if (removed) {
                toast("Deleted account")
                refreshAccountsList()
            } else {
                toast("Account not found")
            }
        }

        refreshAccountsList()
    }

    private fun refreshAccountsList() {
        val users = accountStore.listUsernames()
        accountsListText.text = if (users.isEmpty()) {
            "No accounts.\nCreate one then login from Blabber with:\nUsername: user\nDomain: localhost"
        } else {
            buildString {
                append("Registered accounts:\n\n")
                for (user in users) {
                    append("- ")
                    append(user)
                    append("@localhost\n")
                }
            }.trimEnd()
        }
    }

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(), 16.dp(), 16.dp(), 16.dp())
        }

        val title = TextView(this).apply {
            text = "Account Management"
            textSize = 18f
        }

        val help = TextView(this).apply {
            text = "Create local users for SASL PLAIN login."
            setPadding(0, 8.dp(), 0, 8.dp())
        }

        accountsListText = TextView(this).apply {
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        }

        val listScroll = ScrollView(this).apply {
            addView(
                accountsListText,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        usernameInput = EditText(this).apply {
            hint = "Username (example: alice)"
            inputType = InputType.TYPE_CLASS_TEXT
        }

        passwordInput = EditText(this).apply {
            hint = "Password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        saveButton = Button(this).apply {
            text = "Save / Update Account"
        }

        deleteButton = Button(this).apply {
            text = "Delete Account"
        }

        root.addView(title, fullWidthWrap())
        root.addView(help, fullWidthWrap())
        root.addView(
            listScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        root.addView(usernameInput, fullWidthWrap(topMarginDp = 12))
        root.addView(passwordInput, fullWidthWrap(topMarginDp = 8))
        root.addView(saveButton, fullWidthWrap(topMarginDp = 12))
        root.addView(deleteButton, fullWidthWrap(topMarginDp = 8))

        return root
    }

    private fun fullWidthWrap(topMarginDp: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = topMarginDp.dp()
        }
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
