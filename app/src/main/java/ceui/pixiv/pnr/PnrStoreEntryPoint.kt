package ceui.pixiv.pnr

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface PnrStoreEntryPoint {
    fun io(): PnrStoreIo
    fun weightsStore(): PnrWeightsStore
    fun feedbackQueue(): PnrFeedbackQueue
    fun marksStore(): PnrMarksStore
    fun consumptionStore(): PnrConsumptionStore
    fun candidatePoolStore(): PnrCandidatePoolStore
}
