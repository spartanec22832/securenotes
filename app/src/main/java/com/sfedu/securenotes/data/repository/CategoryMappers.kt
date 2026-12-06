package com.sfedu.securenotes.data.repository

import com.sfedu.securenotes.data.local.CategoryEntity
import com.sfedu.securenotes.domain.model.CategorySummary

internal fun CategoryEntity.toDomain(): CategorySummary =
    CategorySummary(
        id = id,
        name = name
    )
