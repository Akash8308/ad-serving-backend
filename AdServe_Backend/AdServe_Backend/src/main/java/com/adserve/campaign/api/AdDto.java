package com.adserve.campaign.api;

/** {@code id} is optional on input (a new id is assigned) and always present on output. */
public record AdDto(String id, String format, String headline, String creativeUrl, String destinationUrl) { }
