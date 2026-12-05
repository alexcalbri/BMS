package com.ideasdeveloper.bms.server.ui

import com.ideasdeveloper.bms.server.viewas.ViewAsContext
import com.ideasdeveloper.bms.ui.UiAutosave

/**
 * The autosave a form may declare: none while the request belongs to a read-only observation ("ver como", VER_COMO_DISENO.md). The guard already refuses
 * every write of an observation (VIEW_AS_READ_ONLY), but a form that saves by itself would only show errors, so the form is sent with its button instead.
 */
fun UiAutosave.unlessObserving(): UiAutosave? = takeUnless { ViewAsContext.active }
