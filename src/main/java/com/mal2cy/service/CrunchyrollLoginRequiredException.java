package com.mal2cy.service;

import java.io.IOException;

/**
 * Crunchyroll no longer accepts the saved login, so nothing will work until the
 * one-time activation is done again. Retrying does not help.
 */
public class CrunchyrollLoginRequiredException extends IOException {

    public CrunchyrollLoginRequiredException(String message) {
        super(message);
    }
}
