package com.nfcalarmclock.settings.preference

import android.content.Context
import android.util.AttributeSet
import com.nfcalarmclock.log.NacLog
import com.nfcalarmclock.shared.NacSharedPreferences

/**
 * The Statistics row of the main settings, like the one of Speak the time: the text
 * opens the page, the switch beside it turns the recording on or off and shows at a
 * glance whether it is on (2.16).
 */
class NacStatisticsSwitchPreference(
	context: Context,
	attrs: AttributeSet?
) : NacTwoTargetSwitchPreference(context, attrs)
{

	override fun isSwitchOn(shared: NacSharedPreferences): Boolean =
		shared.shouldRecordStatistics

	override fun onSwitchChanged(shared: NacSharedPreferences, state: Boolean)
	{
		shared.shouldRecordStatistics = state
		NacLog.i("Record statistics: $state")
	}

}
