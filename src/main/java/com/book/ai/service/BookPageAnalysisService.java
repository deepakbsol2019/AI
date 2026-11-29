package com.book.ai.service;

import com.book.dto.PdfBatchExtraction;
import com.book.dto.PdfPageBatch;

/** Existing upload-analysis provider boundary; extraction/storage orchestration remains shared. */
public interface BookPageAnalysisService {
    String analyze(PdfPageBatch batch,PdfBatchExtraction previous);
}
