package com.accoffice.library.dto.request;

import jakarta.validation.constraints.NotBlank;

public record FileLocation(String prefixPath, @NotBlank String fileName, boolean internal) {}
