package com.foya.worker.web;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The common wire contract enforced by RequestPolicy and JsonBodyResolver. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Parameter(name = "X-Requested-With", in = ParameterIn.HEADER, required = true,
        schema = @Schema(type = "string", allowableValues = "foya-admin"))
@RequestBody(required = true, content = @Content(mediaType = "application/json", schema = @Schema(type = "object")))
public @interface AdminJson {}
