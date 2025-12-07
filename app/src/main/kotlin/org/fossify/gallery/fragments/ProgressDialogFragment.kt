import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import com.airbnb.lottie.LottieAnimationView
import org.fossify.gallery.R

class ProgressDialogFragment : DialogFragment() {

    private lateinit var progressText: TextView
    private lateinit var gearAnimation: LottieAnimationView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        dialog?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        return inflater.inflate(R.layout.dialog_progress, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        progressText = view.findViewById(R.id.progressText)
        gearAnimation = view.findViewById(R.id.gearAnimation)

        // Play gears animation
        gearAnimation.playAnimation()

        // Blur background if device supports
        val blurBackground = view.findViewById<View>(R.id.blurBackground)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blurBackground.setRenderEffect(
                RenderEffect.createBlurEffect(40f, 40f, Shader.TileMode.CLAMP)
            )
        } else {
            // fallback dim overlay
            blurBackground.alpha = 0.65f
        }
    }

    fun updateProgress(done: Int, total: Int) {
        progressText.text = "Decoding $done / $total images"
    }
}
