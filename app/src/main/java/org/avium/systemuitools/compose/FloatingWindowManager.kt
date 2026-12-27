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
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.net.Uri
import android.util.Log
import android.view.Gravity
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
    private var windowManager: WindowManager? = null
    private var floatingPickerView: View? = null

    private val _images = mutableStateOf<List<Bitmap>>(emptyList())
    private val _selectedImages = mutableStateOf<List<Bitmap>>(emptyList())
    private val _isLoading = mutableStateOf(true)
    private val _isSaving = mutableStateOf(false)

    private inner class FloatingWindowLifeCycleOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
        private val lifecycleRegistry: LifecycleRegistry = LifecycleRegistry(this)
        private val viewModelStoreInstance: ViewModelStore = ViewModelStore()
        private val savedStateRegistryController: SavedStateRegistryController = SavedStateRegistryController.create(this)

        init {
            savedStateRegistryController.performRestore(null)
        }

        override val lifecycle: Lifecycle
            get() = lifecycleRegistry

        override val viewModelStore: ViewModelStore
            get() = viewModelStoreInstance

        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateRegistryController.savedStateRegistry

        fun handleLifecycleEvent(event: Lifecycle.Event) {
            lifecycleRegistry.handleLifecycleEvent(event)
        }
    }

    private var floatingWindowLifeCycleOwner: FloatingWindowLifeCycleOwner? = null

    init {
        windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager?
    }

    fun show() {
        val wm = windowManager ?: return

        if (floatingPickerView != null) {
            Log.w("FloatingWindowManager", "Floating window is already shown.")
            return
        }

        val lifeCycleOwner = FloatingWindowLifeCycleOwner()
        floatingWindowLifeCycleOwner = lifeCycleOwner

        val container = FrameLayout(context)

        val composeView = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        }

        container.addView(composeView)

        container.setViewTreeLifecycleOwner(lifeCycleOwner)
        container.setViewTreeViewModelStoreOwner(lifeCycleOwner)
        container.setViewTreeSavedStateRegistryOwner(lifeCycleOwner)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 0
        }

        try {
            wm.addView(container, params)
            floatingPickerView = container

            lifeCycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            lifeCycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_START)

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
                                Log.e("FloatingWindowManager", "Error saving images", e)
                            } finally {
                                _isSaving.value = false
                                onSaveCompleted()
                                remove()
                            }
                        }
                    },
                    onClose = {
                        onSaveCompleted()
                        remove()
                    },
                    onShareClick = {
                        if (_isSaving.value || _selectedImages.value.isEmpty()) return@FloatingPickerUI
                        val toShare = _selectedImages.value.toList()
                        _isSaving.value = true
                        lifeCycleOwner.lifecycleScope.launch {
                            try {
                                val uris = withContext(Dispatchers.IO) {
                                    prepareShareUris(toShare)
                                }
                                if (uris.isNotEmpty()) {
                                    launchShareChooser(uris)
                                }
                            } catch (e: Exception) {
                                Log.e("FloatingWindowManager", "Error sharing images", e)
                            } finally {
                                _isSaving.value = false
                            }
                        }
                    }
                )
            }
        } catch (e: Exception) {
            Log.e("FloatingWindowManager", "Failed to add floating window", e)
            floatingWindowLifeCycleOwner = null
        }
    }

    fun remove() {
        val wm = windowManager
        val view = floatingPickerView
        val lifeCycleOwner = floatingWindowLifeCycleOwner

        if (wm != null && view != null && view.isAttachedToWindow) {
            try {
                lifeCycleOwner?.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                lifeCycleOwner?.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
                wm.removeView(view)
                floatingPickerView = null
                floatingWindowLifeCycleOwner = null
            } catch (e: Exception) {
                Log.e("FloatingWindowManager", "Error removing floating window", e)
            }
        } else if (view == null || !view.isAttachedToWindow) {
            Log.d("FloatingWindowManager", "Floating window view is null or not attached.")
        } else {
            Log.e("FloatingWindowManager", "WindowManager is null, cannot remove floating window.")
        }
    }

    fun updateImages(bitmaps: List<Bitmap>) {
        _images.value = bitmaps
        _isLoading.value = false
    }

    private fun prepareShareUris(images: List<Bitmap>): ArrayList<Uri> {
        val imageUris = ArrayList<Uri>()
        if (images.isEmpty()) {
            Log.d("FloatingWindowManager", "No images selected for sharing")
            return imageUris
        }

        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val cacheDir = context.externalCacheDir ?: context.cacheDir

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
}
