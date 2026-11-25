package com.daniel.util;

import com.daniel.exception.CommonException;

public class InputSanitizer {
    private InputSanitizer(){}
    public String sanitizeString(String input,boolean canBeEmpty){
        //null
        //empty
        //blank
        if(canBeEmpty&&input==null){
            //throw new CommonException("Value cannot be null",400);
        }else if(input.isBlank()||input==null){
            //throw new CommonException("Value cannot be null or blank ",400);
        }else{
            return input;
        }

        return null;
    }
}
