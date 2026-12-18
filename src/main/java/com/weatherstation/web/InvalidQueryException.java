package com.weatherstation.web;

/**
 * A query the service refuses to answer. Always a 400: the request is well-formed HTTP but asks
 * for something outside what the service can truthfully answer.
 */
public class InvalidQueryException extends RuntimeException {

    private final String title;

    public InvalidQueryException(String title, String detail) {
        super(detail);
        this.title = title;
    }

    public String title() {
        return title;
    }
}
