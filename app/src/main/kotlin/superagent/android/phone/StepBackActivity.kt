package superagent.android.phone

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.window.OnBackInvokedDispatcher

/** Platform predictive back on Android 13+, legacy hardware/gesture key dispatch only on older platforms. */
abstract class StepBackActivity: Activity() {
    protected abstract fun previousStep()
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        if(Build.VERSION.SDK_INT>=33) onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::previousStep)
    }
    override fun onKeyUp(keyCode:Int,event:KeyEvent):Boolean{
        if(Build.VERSION.SDK_INT<33 && keyCode==KeyEvent.KEYCODE_BACK && !event.isCanceled){
            previousStep();return true
        }
        return super.onKeyUp(keyCode,event)
    }
}
