package com.book.ai.service;

import java.util.List;

/** Bounded evidence from the current tenant's existing saved book PDFs. */
public interface BookRetrievalService {
    record Source(long bookId, Long topicId, String title, Integer page, String excerpt) { }
    record Result(List<Source> sources, String note) {
        public Result { sources = List.copyOf(sources); }
    }

    Result searchBookContext(String query, Long bookId);
}
