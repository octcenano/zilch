package com.zilch.ui.screens.mail

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zilch.mail.MailManager
import com.zilch.mail.MailMessage
import kotlinx.coroutines.flow.StateFlow

/**
 * MailViewModel — Puente entre la sección Correo y MailManager.
 */
class MailViewModel(application: Application) : AndroidViewModel(application) {

    private val mailManager = MailManager.getInstance()

    val state: StateFlow<MailManager.ConnectionState> = mailManager.state
    val messages: StateFlow<List<MailMessage>> = mailManager.messages
    val error: StateFlow<String?> = mailManager.error
    val routeThroughTor: StateFlow<Boolean> = mailManager.routeThroughTor
    val accountEmail: StateFlow<String?> = mailManager.accountEmail

    /**
     * Configura y conecta la cuenta.
     *
     * @return Lista de errores de validación (vacía si se conectó)
     */
    fun connect(
        email: String,
        password: String,
        imapHost: String,
        imapPort: Int,
        smtpHost: String,
        smtpPort: Int,
        useTor: Boolean
    ): List<String> {
        val errors = mailManager.configure(
            email = email,
            password = password.toCharArray(),
            imapHost = imapHost,
            imapPort = imapPort,
            smtpHost = smtpHost,
            smtpPort = smtpPort,
            routeThroughTor = useTor
        )
        if (errors.isEmpty()) {
            mailManager.connect()
        }
        return errors
    }

    fun refresh() = mailManager.refresh()

    fun send(to: String, subject: String, body: String, onResult: (String?) -> Unit = {}) {
        mailManager.send(to, subject, body, onResult)
    }

    fun disconnect() = mailManager.disconnect()

    /** Destruye credenciales y mensajes de memoria (irreversible) */
    fun wipe() = mailManager.wipe()

    override fun onCleared() {
        Log.i("MailViewModel", "ViewModel destruido — credenciales permanecen solo en la sesión activa")
        super.onCleared()
    }
}
