package io.uqp.adapter;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LoggingBindingTest
{
    @Test
    void slf4jBindsToTheSimpleProvider()
    {
        // R24: with slf4j-api 1.7 next to slf4j-simple 2.x every log line was dropped (NOP logger)
        assertEquals("org.slf4j.simple.SimpleLoggerFactory", LoggerFactory.getILoggerFactory().getClass().getName());
    }
}
