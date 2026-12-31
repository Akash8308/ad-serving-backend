package com.adserve.serving.api;

import java.util.List;

public record ServeRequest(String publisherId, String requestId, String pageUrl, List<String> keywords,
                           List<String> categories, String region, String adFormat, List<String> audienceSegments) { }
