package com.zilch.ui.screens.mail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zilch.mail.MailConfig
import com.zilch.mail.MailManager
import com.zilch.mail.MailMessage
import com.zilch.ui.theme.DarkPalette

/**
 * MailScreen — Sección de correo: conectar cuenta, leer y enviar.
 *
 * ═══════════════════════════════════════════════════════════════════
 *  SEGURIDAD
 * ═══════════════════════════════════════════════════════════════════
 *
 * - Las credenciales solo viven en memoria de la sesión.
 * - Con "Rutar por Tor" activo, todo el tráfico IMAP/SMTP sale por
 *   SOCKS5 (Tor embebido u Orbot): el proveedor no ve tu IP.
 * - TLS obligatorio: nunca se envían credenciales sin cifrar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MailScreen(
    state: MailManager.ConnectionState,
    messages: List<MailMessage>,
    error: String?,
    routeThroughTor: Boolean,
    accountEmail: String?,
    onConnect: (
        email: String, password: String,
        imapHost: String, imapPort: Int,
        smtpHost: String, smtpPort: Int,
        useTor: Boolean
    ) -> List<String>,
    onRefresh: () -> Unit,
    onDisconnect: () -> Unit,
    onSend: (to: String, subject: String, body: String, onResult: (String?) -> Unit) -> Unit,
    onWipe: () -> Unit
) {
    // ═══════════ Formulario ═══════════
    var email by remember { mutableStateOf(accountEmail ?: "") }
    var password by remember { mutableStateOf("") }
    var imapHost by remember { mutableStateOf("") }
    var imapPort by remember { mutableStateOf(MailConfig.DEFAULT_IMAP_PORT.toString()) }
    var smtpHost by remember { mutableStateOf("") }
    var smtpPort by remember { mutableStateOf(MailConfig.DEFAULT_SMTP_PORT.toString()) }
    var useTor by remember { mutableStateOf(routeThroughTor) }

    var validationErrors by remember { mutableStateOf<List<String>>(emptyList()) }
    var showCompose by remember { mutableStateOf(false) }
    var showWipeConfirm by remember { mutableStateOf(false) }
    var sendResult by remember { mutableStateOf<String?>(null) }

    val isConnected = state == MailManager.ConnectionState.CONNECTED
    val isWorking = state == MailManager.ConnectionState.CONNECTING ||
            state == MailManager.ConnectionState.SENDING

    Scaffold(
        containerColor = DarkPalette.background,
        topBar = {
            TopAppBar(
                title = { Text("Correo") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = DarkPalette.background,
                    titleContentColor = DarkPalette.onBackground
                ),
                actions = {
                    if (isConnected) {
                        IconButton(onClick = onRefresh, enabled = !isWorking) {
                            Icon(Icons.Default.Refresh, contentDescription = "Actualizar")
                        }
                        IconButton(onClick = { showWipeConfirm = true }) {
                            Icon(Icons.Default.Delete, contentDescription = "Borrar credenciales")
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            if (isConnected) {
                ExtendedFloatingActionButton(
                    onClick = { showCompose = true },
                    containerColor = DarkPalette.primary,
                    contentColor = DarkPalette.onPrimary,
                    icon = { Icon(Icons.Default.Edit, contentDescription = null) },
                    text = { Text("Redactar") }
                )
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // ═══════════ Estado de conexión ═══════════
            item {
                ConnectionCard(
                    state = state,
                    error = error,
                    routeThroughTor = useTor,
                    accountEmail = accountEmail,
                    onDisconnect = onDisconnect,
                    isConnected = isConnected
                )
            }

            // ═══════════ Formulario de cuenta ═══════════
            if (!isConnected) {
                item {
                    AccountFormCard(
                        email = email, onEmailChange = { email = it },
                        password = password, onPasswordChange = { password = it },
                        imapHost = imapHost, onImapHostChange = { imapHost = it },
                        imapPort = imapPort, onImapPortChange = { imapPort = it },
                        smtpHost = smtpHost, onSmtpHostChange = { smtpHost = it },
                        smtpPort = smtpPort, onSmtpPortChange = { smtpPort = it },
                        useTor = useTor, onUseTorChange = { useTor = it },
                        validationErrors = validationErrors,
                        isWorking = isWorking,
                        onConnect = {
                            validationErrors = onConnect(
                                email, password,
                                imapHost.trim(), imapPort.toIntOrNull() ?: 993,
                                smtpHost.trim(), smtpPort.toIntOrNull() ?: 465,
                                useTor
                            )
                        }
                    )
                }
            }

            // ═══════════ Bandeja ═══════════
            if (isConnected) {
                if (messages.isEmpty()) {
                    item {
                        Text(
                            text = "Sin mensajes descargados.\nPulsa Actualizar para revisar la bandeja.",
                            color = DarkPalette.onSurfaceVariant,
                            fontSize = 14.sp
                        )
                    }
                } else {
                    items(messages, key = { it.uid }) { message ->
                        MailMessageCard(message)
                    }
                }
            }
        }
    }

    // ═══════════ Diálogo redactar ═══════════
    if (showCompose) {
        ComposeDialog(
            onDismiss = { showCompose = false; sendResult = null },
            onSend = { to, subject, body ->
                onSend(to, subject, body) { result ->
                    sendResult = result
                    if (result == null) showCompose = false
                }
            },
            sendResult = sendResult
        )
    }

    if (showWipeConfirm) {
        AlertDialog(
            onDismissRequest = { showWipeConfirm = false },
            containerColor = DarkPalette.surface,
            title = { Text("¿Borrar credenciales?") },
            text = {
                Text(
                    "Se destruirán la cuenta y los mensajes descargados. " +
                            "Tendrás que volver a configurar la cuenta.",
                    color = DarkPalette.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onWipe()
                        password = ""
                        showWipeConfirm = false
                    }
                ) {
                    Text("Borrar", color = DarkPalette.emergency)
                }
            },
            dismissButton = {
                TextButton(onClick = { showWipeConfirm = false }) {
                    Text("Cancelar")
                }
            }
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════
//  Tarjetas
// ═══════════════════════════════════════════════════════════════════════

@Composable
private fun ConnectionCard(
    state: MailManager.ConnectionState,
    error: String?,
    routeThroughTor: Boolean,
    accountEmail: String?,
    onDisconnect: () -> Unit,
    isConnected: Boolean
) {
    val (statusColor, statusText) = when (state) {
        MailManager.ConnectionState.NO_ACCOUNT ->
            DarkPalette.onSurfaceVariant to "Sin cuenta configurada"
        MailManager.ConnectionState.DISCONNECTED ->
            DarkPalette.onSurfaceVariant to "Desconectado"
        MailManager.ConnectionState.CONNECTING ->
            DarkPalette.torChecking to "Conectando..."
        MailManager.ConnectionState.CONNECTED ->
            DarkPalette.torActive to "Conectado${accountEmail?.let { " — $it" } ?: ""}"
        MailManager.ConnectionState.SENDING ->
            DarkPalette.torChecking to "Enviando..."
        MailManager.ConnectionState.ERROR ->
            DarkPalette.error to (error ?: "Error de conexión")
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DarkPalette.surfaceVariant.copy(alpha = 0.6f))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(statusColor)
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(statusText, color = DarkPalette.onBackground, fontSize = 14.sp)
            if (routeThroughTor) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Shield,
                        contentDescription = null,
                        tint = DarkPalette.torActive,
                        modifier = Modifier.size(13.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "Tráfico IMAP/SMTP por Tor (SOCKS5)",
                        color = DarkPalette.torActive,
                        fontSize = 11.sp
                    )
                }
            }
        }
        if (isConnected) {
            TextButton(onClick = onDisconnect) { Text("Desconectar") }
        }
    }
}

@Composable
private fun AccountFormCard(
    email: String, onEmailChange: (String) -> Unit,
    password: String, onPasswordChange: (String) -> Unit,
    imapHost: String, onImapHostChange: (String) -> Unit,
    imapPort: String, onImapPortChange: (String) -> Unit,
    smtpHost: String, onSmtpHostChange: (String) -> Unit,
    smtpPort: String, onSmtpPortChange: (String) -> Unit,
    useTor: Boolean, onUseTorChange: (Boolean) -> Unit,
    validationErrors: List<String>,
    isWorking: Boolean,
    onConnect: () -> Unit
) {
    var showPassword by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DarkPalette.surfaceVariant.copy(alpha = 0.6f))
            .padding(16.dp)
    ) {
        Text(
            "Conectar cuenta de correo",
            color = DarkPalette.onBackground,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp
        )
        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = email,
            onValueChange = onEmailChange,
            label = { Text("Correo (usuario@dominio)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = mailFieldColors()
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            label = { Text("Contraseña / token de app") },
            singleLine = true,
            visualTransformation = if (showPassword) androidx.compose.ui.text.input.VisualTransformation.None
            else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(
                        if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (showPassword) "Ocultar" else "Mostrar"
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
            colors = mailFieldColors()
        )

        Spacer(Modifier.height(12.dp))
        Text("Recepción (IMAP)", color = DarkPalette.onSurfaceVariant, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = imapHost,
                onValueChange = onImapHostChange,
                label = { Text("Servidor") },
                singleLine = true,
                modifier = Modifier.weight(1f),
                colors = mailFieldColors()
            )
            OutlinedTextField(
                value = imapPort,
                onValueChange = onImapPortChange,
                label = { Text("Puerto") },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = KeyboardType.Number
                ),
                modifier = Modifier.width(90.dp),
                colors = mailFieldColors()
            )
        }

        Spacer(Modifier.height(12.dp))
        Text("Envío (SMTP)", color = DarkPalette.onSurfaceVariant, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = smtpHost,
                onValueChange = onSmtpHostChange,
                label = { Text("Servidor") },
                singleLine = true,
                modifier = Modifier.weight(1f),
                colors = mailFieldColors()
            )
            OutlinedTextField(
                value = smtpPort,
                onValueChange = onSmtpPortChange,
                label = { Text("Puerto") },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = KeyboardType.Number
                ),
                modifier = Modifier.width(90.dp),
                colors = mailFieldColors()
            )
        }

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.Shield,
                    contentDescription = null,
                    tint = DarkPalette.torActive,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Rutar por Tor", color = DarkPalette.onBackground, fontSize = 13.sp)
            }
            Switch(checked = useTor, onCheckedChange = onUseTorChange)
        }

        if (validationErrors.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            validationErrors.forEach { err ->
                Text("• $err", color = DarkPalette.error, fontSize = 12.sp)
            }
        }

        Spacer(Modifier.height(14.dp))
        Button(
            onClick = onConnect,
            enabled = !isWorking,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(
                containerColor = DarkPalette.primary,
                contentColor = DarkPalette.onPrimary
            )
        ) {
            if (isWorking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = DarkPalette.onPrimary,
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(if (isWorking) "Conectando..." else "Conectar")
        }

        Text(
            "TLS obligatorio. Las credenciales no se guardan en disco.",
            color = DarkPalette.textMuted,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}

@Composable
private fun MailMessageCard(message: MailMessage) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DarkPalette.surfaceVariant.copy(alpha = 0.4f))
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                message.from.ifBlank { "(remitente oculto)" },
                color = DarkPalette.primary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f, fill = false)
            )
            Text(
                message.date.take(16),
                color = DarkPalette.textMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            message.subject,
            color = DarkPalette.onBackground,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun ComposeDialog(
    onDismiss: () -> Unit,
    onSend: (to: String, subject: String, body: String) -> Unit,
    sendResult: String?
) {
    var to by remember { mutableStateOf("") }
    var subject by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DarkPalette.surface,
        title = { Text("Redactar") },
        text = {
            Column {
                OutlinedTextField(
                    value = to,
                    onValueChange = { to = it },
                    label = { Text("Para") },
                    singleLine = true,
                    colors = mailFieldColors()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = subject,
                    onValueChange = { subject = it },
                    label = { Text("Asunto") },
                    singleLine = true,
                    colors = mailFieldColors()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text("Mensaje") },
                    minLines = 4,
                    maxLines = 8,
                    colors = mailFieldColors()
                )
                if (sendResult != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(sendResult ?: "", color = DarkPalette.error, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSend(to.trim(), subject, body) },
                enabled = to.isNotBlank() && subject.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = DarkPalette.primary,
                    contentColor = DarkPalette.onPrimary
                )
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text("Enviar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        }
    )
}

@Composable
private fun mailFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = DarkPalette.onBackground,
    unfocusedTextColor = DarkPalette.onBackground,
    focusedBorderColor = DarkPalette.primary,
    unfocusedBorderColor = DarkPalette.border,
    focusedLabelColor = DarkPalette.primary,
    unfocusedLabelColor = DarkPalette.onSurfaceVariant,
    cursorColor = DarkPalette.primary
)
