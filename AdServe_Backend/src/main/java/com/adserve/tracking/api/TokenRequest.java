package com.adserve.tracking.api;

/** The signed token from the serve response is the only input; campaign, ad and event ids are never client-supplied. */
public record TokenRequest(String token) { }
