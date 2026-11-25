package com.daniel.util;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import com.daniel.exception.CommonException;

public class SanitizeString {
    InputSanitizer inputSanitizer;

    //happy path
    @Test 
    void should_return_on_Non_NullOrBlankInputString(){
        String input = "Test input";
        String result = inputSanitizer.sanitizeString(input,false);
        assertEquals(input,result);
    }

    @Test 
    void should_throw_400_on_nullInputString(){
        String input=null;
        String results = inputSanitizer.sanitizeString(input,false);
        assertThrows(CommonException.class,()->inputSanitizer.sanitizeString(input,false));
    }

    @Test 
    void should_throw_400_on_BlankInputStringWhenItsMandatory(){
        String input="";
        assertThrows(CommonException.class,()->inputSanitizer.sanitizeString(input,false));
    }

    @Test 
    void should_Not_Throw_400_on_BlankInputStringwhenItsNotMandatory(){
        String input="";
        assertDoesNotThrow(()->inputSanitizer.sanitizeString(input,true));
    }

    //message of the throws
}
