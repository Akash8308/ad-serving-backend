package com.adserve.campaign.api;

import java.util.List;

public record TargetingDto(List<String> keywords, List<String> categories, List<String> regions,
                           List<String> audienceSegments) { }
