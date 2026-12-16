package com.memoryvault.app.di

import com.memoryvault.app.ml.rag.ImageCaptioner
import com.memoryvault.app.ml.rag.LlmService
import com.memoryvault.app.ml.rag.QueryExpander
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class RagModule {

    @Binds
    abstract fun bindQueryExpander(impl: LlmService): QueryExpander

    @Binds
    abstract fun bindRouteReader(impl: LlmService): com.memoryvault.app.ml.facts.RouteReader

    @Binds
    abstract fun bindImageCaptioner(impl: LlmService): ImageCaptioner
}
