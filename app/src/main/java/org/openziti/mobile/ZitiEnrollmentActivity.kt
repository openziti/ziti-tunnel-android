/*
 * Copyright (c) 2025 NetFoundry. All rights reserved.
 */

package org.openziti.mobile

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.auth.AuthTabIntent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.openziti.mobile.databinding.ActivityZitiEnrollmentBinding
import org.openziti.mobile.model.Identity
import timber.log.Timber
import java.net.URL


class ZitiEnrollmentActivity : AppCompatActivity() {

    companion object {
        val TAG: String = ZitiEnrollmentActivity::class.java.simpleName

        // how long to wait for the controller to offer its external signers
        private const val AUTH_WAIT = 30_000L

        // how long to wait for the identity to authenticate once the login page has closed
        private const val LOGIN_WAIT = 30_000L
    }

    private val model get() = (application as ZitiMobileEdgeApp).model

    // string shown while an identity added without credentials is being logged in
    private var busy by mutableStateOf<Int?>(null)

    private val authLauncher = AuthTabIntent.registerActivityResultLauncher(this, this::onAuthResult)

    // a token opened from another app skips the main screen, which asks for this at launch;
    // enroll whatever the answer is, the controller may not be on the local network
    private val localNetworkPermission = registerForActivityResult(RequestPermission()) {
        Timber.tag(TAG).i("local network permission granted[$it]")
        intent.data?.let(::enroll)
    }

    // set when the login page has closed, whether the login completed or the user dismissed it
    private val authTabClosed = MutableStateFlow(false)

    private lateinit var binding: ActivityZitiEnrollmentBinding
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityZitiEnrollmentBinding.inflate(layoutInflater)
        setContentView(binding.root)

        intent.data?.let {
            if (!needsLocalNetworkPermission()) {
                enroll(it)
            } else if (savedInstanceState == null) {
                localNetworkPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
        }

        supportActionBar?.let { bar ->
            bar.setDisplayShowHomeEnabled(true)
            bar.setDisplayHomeAsUpEnabled(true)
        }

        val scanLauncher = registerForActivityResult(ScanContract()) {
            if (it.contents == null) {
                Toast.makeText(this@ZitiEnrollmentActivity, "Cancelled", Toast.LENGTH_LONG).show()
            } else {
                enroll(it.contents)
            }
        }

        val jwtLauncher = registerForActivityResult(StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) {
                it.data?.data?.let {uri ->
                    enroll(uri)
                }
            }
        }

        binding.enrollmentContent.setContent {
            val urlDialog = remember { mutableStateOf(false) }
            if (urlDialog.value) {
                URLDialog { url ->
                    urlDialog.value = false
                    url?.let { enroll(it) } ?: Toast.makeText(this@ZitiEnrollmentActivity, "Cancelled", Toast.LENGTH_LONG).show()
                }
            }

            Column {
                EnrollmentTitle { this@ZitiEnrollmentActivity.finish() }

                busy?.let {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        Text(stringResource(it))
                    }
                }

                EnrollmentCard(R.drawable.jwt, R.string.keyaction) {
                    jwtEnroll(jwtLauncher)
                }
                EnrollmentCard(R.drawable.qr, R.string.qraction) {
                    qrEnroll(scanLauncher)
                }
                EnrollmentCard(R.drawable.link, R.string.enroll_with_url) {
                    urlDialog.value = true
                }
            }
        }
    }

    private fun jwtEnroll(launcher: ActivityResultLauncher<Intent>) {
        val intent = Intent(Intent.ACTION_GET_CONTENT)
        intent.type = "*/*"
        launcher.launch(intent)
    }

    private fun qrEnroll(scanLauncher: ActivityResultLauncher<ScanOptions>) {
        val scanOptions = ScanOptions().apply {
            setDesiredBarcodeFormats(BarcodeFormat.QR_CODE.name)
            setPrompt("Scan enrollment code")
            setOrientationLocked(false)
            setCameraId(0)
        }
        scanLauncher.launch(scanOptions)
    }

    private fun enroll(jwt: String) {
        if (busy != null) return

        val resultFuture = model.enroll(jwt)

        lifecycleScope.launch {
            runCatching {
                resultFuture.await()
            }.onSuccess { cfg ->
                val identity = cfg?.let { model.identity(it.identifier) }
                if (identity?.enrollPending() == true) {
                    awaitLogin(identity)
                } else {
                    enrolled()
                }
            }.onFailure { ex ->
                Timber.tag(TAG).e(ex, "enrollment failed")
                Toast.makeText(this@ZitiEnrollmentActivity, ex.localizedMessage, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun enrolled() {
        finish()
        Toast.makeText(this, "enrolled!", Toast.LENGTH_LONG).show()
    }

    private fun addedNotEnrolled() {
        busy = null
        finish()
        Toast.makeText(this, R.string.enroll_login_later, Toast.LENGTH_LONG).show()
    }

    /**
     * The identity was added without credentials: wait for the controller to offer its external signers,
     * pick one (and how to create the identity) and finish when the login completes.
     */
    private suspend fun awaitLogin(identity: Identity) {
        busy = R.string.enroll_contacting_controller
        val state = withTimeoutOrNull(AUTH_WAIT) {
            identity.authStates().first { it is Identity.AuthJWT || it is Identity.Authenticated }
        }

        when (state) {
            is Identity.AuthJWT -> chooseLogin(identity, state.providers, onCancel = ::addedNotEnrolled) { provider, mode ->
                busy = R.string.enroll_waiting_for_login
                authTabClosed.value = false
                identity.login(this, authLauncher, provider, mode, onFailure = ::addedNotEnrolled)
                lifecycleScope.launch {
                    // no limit while the login page is open; once it has closed the identity
                    // authenticates within moments, or the login did not complete
                    val authenticated = merge(
                        identity.authStates().filter { it is Identity.Authenticated }.map { true },
                        authTabClosed.filter { it }.map { delay(LOGIN_WAIT); false },
                    ).first()
                    if (authenticated) enrolled() else addedNotEnrolled()
                }
            }
            is Identity.Authenticated -> enrolled()
            else -> addedNotEnrolled()
        }
    }

    private fun onAuthResult(result: AuthTabIntent.AuthResult) {
        Timber.tag(TAG).i("external auth completed: result[${result.resultCode}]")
        authTabClosed.value = true
        Toast.makeText(this, result.message(), Toast.LENGTH_LONG).show()
    }

    private fun enroll(jwtUri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            application.contentResolver.openInputStream(jwtUri)?.reader()?.use {
                enroll(it.readText())
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

//    private fun showCertDialog() {
//        AlertDialog.Builder(this)
//                .setIcon(android.R.drawable.ic_secure)
//                .setTitle("Certificate required for enrollment")
//                .setNegativeButton(android.R.string.cancel) { _, _ -> }
//                .setPositiveButton("Select") { _, _ ->
//                    val launcher = registerForActivityResult(StartActivityForResult()) {
//                        if (it.resultCode == Activity.RESULT_OK) {
//                            it.data?.data?.let {
//                                Log.i(TAG, "cert $it")
//                                // TODO enrollWithCert(it)
//                            }
//                        }
//                    }
//                    val intent = Intent(Intent.ACTION_GET_CONTENT)
//                    intent.type = "application/x-pkcs12"
//
//                    launcher.launch(intent)
//                }
//                .show()
//    }
}

@Composable
fun EnrollmentTitle(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .padding(16.dp)
            .fillMaxWidth(),
        horizontalArrangement = Arrangement.End) {
        Text(
            stringResource(R.string.add_identity),
            textAlign = TextAlign.Center,
            style = TextStyle(
                color = colorResource(R.color.colorTitle),
                fontFamily = FontFamily(Font(R.font.russo_one)),
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold
            ),
            modifier = Modifier
                .align(Alignment.CenterVertically)
                .weight(1.0F)
        )

        Image(
            painter = painterResource(R.drawable.close),
            contentDescription = stringResource(R.string.esc),
            modifier = Modifier
                .padding(8.dp)
                .align(Alignment.CenterVertically)
                .clickable { onClick() }
        )
    }
}

@Composable
fun EnrollmentCard(imageId: Int, textId: Int, onClick: () -> Unit) {
    Card(
        modifier = Modifier.padding(4.dp),
        colors = CardDefaults.cardColors(
            containerColor = colorResource(androidx.cardview.R.color.cardview_light_background)
        ),
        border = BorderStroke(1.dp, Color.Black),
        onClick = onClick
    ) {
        val modifier = Modifier
            .padding(16.dp)
            .fillMaxWidth()
            .align(Alignment.CenterHorizontally)
        Image(
            modifier = modifier.size(100.dp),
            painter = painterResource(imageId),
            contentScale = ContentScale.Fit,
            contentDescription = stringResource(textId)
        )
        Text(
            stringResource(textId),
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            style = TextStyle(
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold),
            textAlign = TextAlign.Center)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun URLDialog(onConfirm: (str: String?) -> Unit) {
    val clippy = LocalClipboardManager.current
    var url by remember { mutableStateOf("") }
    var urlError by remember { mutableStateOf(false) }

    AlertDialog(
        modifier = Modifier.fillMaxWidth(0.92f),
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = true,
            dismissOnClickOutside = true,
            dismissOnBackPress = true
        ),
        shape = RoundedCornerShape(20.dp),
        onDismissRequest = { onConfirm(null) },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(url) },
                enabled = url.isNotBlank() && !urlError
            ) {
                Text(text = "Confirm")
            }
        },
        dismissButton = {
            TextButton(onClick = { onConfirm(null) }) {
                Text(text = "Cancel")
            }
        },
        title = { Text(text = "Enter Controller URL", fontSize = 18.sp) },
        text = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {

                OutlinedTextField(
                    value = url,
                    onValueChange = { txt ->
                        runCatching { url = txt; URL(txt) }
                            .onSuccess { urlError = false }
                            .onFailure { urlError = true }
                    },
                    isError = urlError,
                    label = { Text("Controller URL") },
                    modifier = Modifier.weight(1F)
                )
                clippy.getText()?.let {
                    if (it.text.startsWith("https://")) {
                        TextButton(onClick = { url = it.text }) {
                            Text(text = "Paste URL\nyou copied")
                        }
                    }
                }
            }
        })
}

@Composable
@Preview
fun URLDialogPreview() {
    URLDialog{}
}
