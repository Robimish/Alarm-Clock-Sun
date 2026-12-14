package com.nfcalarmclock.view

import android.graphics.Rect
import android.view.View
import android.widget.ScrollView
import androidx.core.view.doOnLayout

/**
 * Scroll so that the given view, somewhere inside this scroll view, sits in the
 * middle of it (2.16).
 *
 * Used by the sound pickers: the sound already chosen is shown straight away,
 * instead of having to scroll down a long list to find it.
 */
fun ScrollView.scrollToCenter(view: View)
{
	doOnLayout {
		post {

			// The view is no longer in this scroll view
			if (!isAttachedToWindow || !view.isAttachedToWindow)
			{
				return@post
			}

			try
			{
				// Where the view is, inside the contents of the scroll view
				val rect = Rect()

				view.getDrawingRect(rect)
				offsetDescendantRectToMyCoords(view, rect)

				// Put its middle in the middle of what can be seen
				val visibleHeight = height - paddingTop - paddingBottom
				val y = rect.centerY() - paddingTop - visibleHeight / 2

				scrollTo(0, y.coerceAtLeast(0))
			}
			catch (_: IllegalArgumentException)
			{
				// Not a descendant after all. Leave the scroll as it is
			}

		}
	}
}
