package com.daniel.util;

import java.util.logging.Logger;
import java.util.regex.Pattern;

import com.daniel.exception.CommonException;

public class InputSanitizer {
    private final static Logger log  = Logger.getLogger(InputSanitizer.class.getClass().getName());
    
    private InputSanitizer(){}
    public static final String sanitizeString(String input,boolean canBeEmpty){
        //null
        //empty
        //blank
        boolean hasSpecialChars = Pattern.matches("[a-zA-z0-9]", input);
        if((canBeEmpty&&input==null)||hasSpecialChars){
            log.warning("Input is null ");
            throw new CommonException("Value cannot be null",400);
        }else if(input.isBlank()||input==null||hasSpecialChars){
             log.warning("Input is null or blank");
            throw new CommonException("Value cannot be null or blank ",400);
        }else{
            return input;
        }
    }

    public static void sanitizeString(String...inputs){
        for(String s : inputs){
            sanitizeString(s,false);
        }
    }

    public static void sanitizeObject(Object o){
        if(o==null){
             log.warning("Object is null ");
            throw new CommonException("Object cannot be null",400);
        }
    }
}
