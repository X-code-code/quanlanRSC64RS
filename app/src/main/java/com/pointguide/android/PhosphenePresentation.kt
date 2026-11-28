package com.pointguide.android

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Display
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Secondary display output for AR glasses (e.g. XREAL One Pro 1920x1080 Presentation display).
 * Shows pure black background with active phosphene dots while keeping controls on the phone.
 */
class PhosphenePresentation(
    outerContext: Context,
    display: Display,
    private var initialConfig: GuideConfig,
    private var initialRenderer: PhospheneRenderer,
) : Presentation(outerContext, display) {

    private var outputView: PhospheneOutputView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }
        val view = PhospheneOutputView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            showDiagnosticLayout = false
            bind(initialConfig, initialRenderer)
        }
        outputView = view
        root.addView(view)
        setContentView(root)
    }

    fun bind(config: GuideConfig, renderer: PhospheneRenderer) {
        initialConfig = config
        initialRenderer = renderer
        outputView?.bind(config, renderer)
    }

    fun setDiagnosticLayout(show: Boolean) {
        outputView?.showDiagnosticLayout = show
    }

    fun updateGuide(guide: GuideResult, extraHandPointId: String? = null) {
        outputView?.updateGuide(guide, extraHandPointId)
    }
}
