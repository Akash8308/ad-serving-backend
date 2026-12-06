package com.adserve.api;

/** HTTP status plus a stable machine-readable code (design section 10.2). */
public record ApiError(int status, String code, String message) { }
