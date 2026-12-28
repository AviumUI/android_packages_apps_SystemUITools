/*
 * Copyright (C) 2025-2026 The AviumUI Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.avium.systemuitools.compose

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.net.Uri
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.avium.systemuitools.ImageSaver
import org.avium.systemuitools.R
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FloatingWindowManager(
    private val context: Context,
    private val onSaveCompleted: () -> Unit
) {
    private val windowContext: Context = run {
        val display = context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            context.createWindowContext(
                display,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                null
            )
        } else {
            context
        }
    }
    private var windowManager: WindowManager? = null
    private var floatingPickerView: View? = null

    private val _images = mutableStateOf<List<Bitmap>>(emptyList())
    private val _selectedImages = mutableStateOf<List<Bitmap>>(emptyList())
    private val _isLoading = mutableStateOf(true)
    private val _isSaving = mutableStateOf(false)

    val isShown: Boolean
        get() = floatingPickerView != null

    private inner class FloatingWindowLifeCycleOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
        private val lifecycleRegistry: LifecycleRegistry = LifecycleRegistry(this)
        private val viewModelStoreInstance: ViewModelStore = ViewModelStore()
        private val savedStateRegistryController: SavedStateRegistryController = SavedStateRegistryController.create(this)
        private var currentState: Lifecycle.State = Lifecycle.State.INITIALIZED

        init {
            savedStateRegistryController.performRestore(null)
        }

        override val lifecycle: Lifecycle
            get() = lifecycleRegistry

        override val viewModelStore: ViewModelStore
            get() = viewModelStoreInstance

        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateRegistryController.savedStateRegistry

        fun moveToResumed() {
            if (currentState == Lifecycle.State.INITIALIZED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
                currentState = Lifecycle.State.RESUMED
            }
        }

        fun destroy() {
            if (currentState == Lifecycle.State.RESUMED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
                currentState = Lifecycle.State.DESTROYED
            } else if (currentState != Lifecycle.State.INITIALIZED && currentState != Lifecycle.State.DESTROYED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
                currentState = Lifecycle.State.DESTROYED
            }
            viewModelStoreInstance.clear()
        }
    }

    private var floatingWindowLifeCycleOwner: FloatingWindowLifeCycleOwner? = null

    init {
        windowManager = windowContext.getSystemService(WindowManager::class.java)
    }

    fun resetForNewCapture() {
        _selectedImages.value = emptyList()
        _images.value = emptyList()
        _isLoading.value = true
    }

    fun show() {
        val wm = windowManager
        if (wm == null) {
            Log.e(TAG, "WindowManager is null, cannot show floating window.")
            onSaveCompleted()
            return
        }

        if (floatingPickerView != null) {
            Log.w(TAG, "Floating window is already shown.")
            return
        }

        val lifeCycleOwner = FloatingWindowLifeCycleOwner()
        floatingWindowLifeCycleOwner = lifeCycleOwner

        val container = object : FrameLayout(windowContext) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    if (!_isSaving.value) {
                        dismiss()
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusableInTouchMode = true
        }

        val composeView = ComposeView(windowContext).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        }

        container.addView(composeView)

        container.setViewTreeLifecycleOwner(lifeCycleOwner)
        container.setViewTreeViewModelStoreOwner(lifeCycleOwner)
        container.setViewTreeSavedStateRegistryOwner(lifeCycleOwner)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 0
        }

        try {
            wm.addView(container, params)
            floatingPickerView = container
            container.requestFocus()

            lifeCycleOwner.moveToResumed()

            composeView.setContent {
                FloatingPickerUI(
                    images = _images,
                    selectedImages = _selectedImages,
                    isLoading = _isLoading,
                    isSaving = _isSaving,
                    onImageClick = { bitmap ->
                        if (_isSaving.value) return@FloatingPickerUI
                        _selectedImages.value = if (_selectedImages.value.contains(bitmap)) {
                            _selectedImages.value.filterNot { it === bitmap }
                        } else {
                            _selectedImages.value + bitmap
                        }
                    },
                    onToggleSelectAll = {
                        if (_isSaving.value) return@FloatingPickerUI
                        val all = _images.value
                        _selectedImages.value = if (_selectedImages.value.size == all.size && all.isNotEmpty()) {
                            emptyList()
                        } else {
                            all
                        }
                    },
                    onClearSelection = {
                        if (!_isSaving.value) {
                            _selectedImages.value = emptyList()
                        }
                    },
                    onSaveClick = {
                        if (_isSaving.value || _selectedImages.value.isEmpty()) return@FloatingPickerUI
                        val toSave = _selectedImages.value.toList()
                        _isSaving.value = true
                        lifeCycleOwner.lifecycleScope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    ImageSaver.saveBitmaps(context, toSave)
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Error saving images", e)
                            } finally {
                                _isSaving.value = false
                                dismiss()
                            }
                        }
                    },
                    onClose = {
                        dismiss()
                    },
                    onShareClick = {
                        if (_isSaving.value || _selectedImages.value.isEmpty()) return@FloatingPickerUI
                        val toShare = _selectedImages.value.toList()
                        _isSaving.value = true
                        lifeCycleOwner.lifecycleScope.launch {
                            var shared = false
                            try {
                                val uris = withContext(Dispatchers.IO) {
                                    prepareShareUris(toShare)
                                }
                                if (uris.isNotEmpty()) {
                                    launchShareChooser(uris)
                                    shared = true
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Error sharing images", e)
                            } finally {
                                _isSaving.value = false
                                if (shared) {
                                    dismiss()
                                }
                            }
                        }
                    }
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add floating window", e)
            remove()
            onSaveCompleted()
        }
    }

    private fun dismiss() {
        remove()
        onSaveCompleted()
    }

    fun remove() {
        val wm = windowManager
        val view = floatingPickerView
        val lifeCycleOwner = floatingWindowLifeCycleOwner

        floatingPickerView = null
        floatingWindowLifeCycleOwner = null

        try {
            lifeCycleOwner?.destroy()
        } catch (e: Exception) {
            Log.e(TAG, "Error tearing down floating window lifecycle", e)
        }

        if (wm != null && view != null && view.isAttachedToWindow) {
            try {
                wm.removeView(view)
            } catch (e: Exception) {
                Log.e(TAG, "Error removing floating window", e)
            }
        }

        _selectedImages.value = emptyList()
        _images.value = emptyList()
        _isLoading.value = false
        _isSaving.value = false
    }

    fun updateImages(bitmaps: List<Bitmap>) {
        _selectedImages.value = emptyList()
        _images.value = bitmaps
        _isLoading.value = false
    }

    private fun pruneShareCache(cacheDir: File) {
        val cutoffMs = System.currentTimeMillis() - SHARE_CACHE_TTL_MS
        val existing = cacheDir.listFiles { file ->
            file.isFile && file.name.startsWith("JPEG_") && file.name.endsWith(".jpg")
        } ?: return
        existing.forEach { file ->
            if (file.lastModified() < cutoffMs) {
                runCatching { file.delete() }
            }
        }
    }

    private fun prepareShareUris(images: List<Bitmap>): ArrayList<Uri> {
        val imageUris = ArrayList<Uri>()
        if (images.isEmpty()) {
            Log.d(TAG, "No images selected for sharing")
            return imageUris
        }

        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cacheDir = context.externalCacheDir ?: context.cacheDir
        pruneShareCache(cacheDir)

        images.forEachIndexed { index, bitmap ->
            val imageFileName = "JPEG_${timeStamp}_$index.jpg"
            val imageFile = File(cacheDir, imageFileName)

            FileOutputStream(imageFile).use { outputStream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 100, outputStream)
            }

            val contentUri = FileProvider.getUriForFile(
                context,
                "org.avium.systemuitools.fileprovider",
                imageFile
            )
            imageUris.add(contentUri)
        }
        return imageUris
    }

    private fun launchShareChooser(imageUris: ArrayList<Uri>) {
        val shareIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, imageUris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val chooserIntent = Intent.createChooser(shareIntent, context.getString(R.string.share)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        context.startActivity(chooserIntent)
    }

    companion object {
        private const val TAG = "FloatingWindowManager"
        private const val SHARE_CACHE_TTL_MS = 10 * 60 * 1000L
    }
}
