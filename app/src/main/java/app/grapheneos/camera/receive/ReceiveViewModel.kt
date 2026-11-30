package app.grapheneos.camera.receive

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.Executors

class ReceiveViewModel(private val app: Application) : ViewModel() {
    data class State(
        val transfer: ReceiveSession.State = ReceiveSession.State(),
        val decoder: DecoderClient.Status = DecoderClient.Status.CONNECTING,
        val saved: SavedFile? = null,
        val saving: Boolean = false,
        val saveFailed: Boolean = false,
        val cameraFailed: Boolean = false,
        val detail: Boolean = false,
        val detailsShown: Boolean = false
    )

    private val main = Handler(Looper.getMainLooper())
    private val mutableState = MutableLiveData(State())
    val state: LiveData<State> = mutableState
    val workers = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 4)
    private val saver = Executors.newSingleThreadExecutor { Thread(it, "qr-save") }
    private var pendingFile: ReceiveSession.ReceivedFile? = null
    @Volatile private var cleared = false
    @Volatile private var epoch = 0L

    val session = ReceiveSession(
        ReceiveSession.newSolverThread(),
        onState = { transfer ->
            val ticket = epoch
            main.post {
                if (!cleared && ticket == epoch) update { it.copy(transfer = transfer) }
            }
        },
        onFile = { file ->
            val ticket = epoch
            main.post {
                if (!cleared && ticket == epoch) {
                    pendingFile = file
                    retrySave()
                }
            }
        }
    )

    val decoder = DecoderClient(app, workers) { status ->
        if (!cleared) update { it.copy(decoder = status) }
    }

    private fun update(transform: (State) -> State) {
        mutableState.value = transform(mutableState.value!!)
    }

    fun setCameraFailed(failed: Boolean) = update { it.copy(cameraFailed = failed) }
    fun toggleDetail() = update { it.copy(detail = !it.detail) }
    fun toggleDetails() = update { it.copy(detailsShown = !it.detailsShown) }

    fun restart() {
        epoch++
        pendingFile = null
        update {
            it.copy(
                transfer = ReceiveSession.State(), saved = null, saving = false,
                saveFailed = false, cameraFailed = false
            )
        }
        session.reset()
    }

    fun retrySave() {
        val file = pendingFile ?: return
        if (mutableState.value!!.saving || cleared) return
        val ticket = epoch
        update { it.copy(saving = true, saveFailed = false) }
        saver.execute {
            val result = runCatching { ReceivedFileStore.save(app, file.fileName, file.bytes) }
            main.post {
                if (!cleared && ticket == epoch) {
                    result.fold(
                        onSuccess = { saved ->
                            pendingFile = null
                            update { it.copy(saved = saved, saving = false, saveFailed = false) }
                        },
                        onFailure = { update { it.copy(saving = false, saveFailed = true) } }
                    )
                }
            }
        }
    }

    override fun onCleared() {
        cleared = true
        epoch++
        session.close()
        decoder.close()
        saver.shutdown()
        pendingFile = null
        main.removeCallbacksAndMessages(null)
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(ReceiveViewModel::class.java))
            @Suppress("UNCHECKED_CAST")
            return ReceiveViewModel(context.applicationContext as Application) as T
        }
    }
}
