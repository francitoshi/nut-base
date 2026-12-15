/*
 * Copyright (C) 2024-2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent;

import java.util.logging.Level;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;

/**
 *
 * @author franci
 */
public class GeneratorTest
{

    static Generator<Character> letters(int n, int capacity)
    {
        return new Generator.Safe<Character>(capacity)
        {
            @Override
            public void run()
            {
                for (int i = 0; i < n && !isShutdown(); i++)
                {
                    this.yield((char) ('A' + i));
                }
            }
        };
    }

    static Generator<Integer> numbers(int n, int capacity)
    {
        return new Generator.Safe<Integer>(capacity)
        {
            @Override
            public void run()
            {
                for (int i = 0; i < n && !isShutdown(); i++)
                {
                    this.yield(i);
                }
            }
        };
    }

    /**
     * Test of iterator method, of class Generator.
     */
    @Test
    public void testIterator()
    {
        for (Character ch : letters(26, 0))
        {
            for (int num : numbers(99, 0))
            {
                System.out.print(" " + ch + num);
            }
            System.out.println();
        }
        for (Character ch : letters(26, 5))
        {
            numbers(99, 10).forEach((num) -> System.out.print(" " + ch + num));
            System.out.println();
        }
        Generator<Integer> x = numbers(99, 0);
    }
    
    /**
     * Test of shutdown method, of class Generator.
     */
    @Test
    public void testShutdown() throws InterruptedException
    {
        Generator<Character> instance = letters(26, 0);
        for (Character ch : instance)
        {
            Thread.sleep(ch);
            instance.shutdown();
        }
        instance = letters(26, 10);
        for (Character ch : instance)
        {
            Thread.sleep(ch);
            instance.shutdown();
        }
        instance.reset();
        int count=0;
        //run instance twice it should work
        for (Character ch : instance)
        {
            count++;
        }
        instance.shutdown();
        assertTrue(count>0);
    }
    /**
     * Test of shutdown method, of class Generator.
     */
    @Test
    public void testShutdownNow() throws InterruptedException
    {
        // the interrupted producer aborts with the expected
        // IllegalStateException and the Generator logs it: the interruption
        // is deliberate, so the logger is silenced for the duration instead
        // of spilling the stack trace to the test output
        Logger logger = Logger.getLogger(Generator.class.getName());
        Level level = logger.getLevel();
        logger.setLevel(Level.OFF);
        try
        {
            Generator<Character> instance = letters(26, 20);
            int count = 0;
            for (Character ch : instance)
            {
                count++;
                Thread.sleep(100);
                instance.shutdownNow();
            }
            assertEquals(1,count);
            instance.reset();
            count=0;
            //run instance twice it should work
            for (Character ch : instance)
            {
                count++;
                instance.shutdownNow();
            }
            assertTrue(count>0);
        }
        finally
        {
            logger.setLevel(level);
        }
    }
    /**
     * Test of nesting loops
     */
    @Test
    public void testNestedLoop()
    {
        Generator<Character> instance0 = letters(26, 0);
        int count = 0;
        char[] c = new char[26];
        for (Character ch : instance0)
        {
            c[count++] = ch;
            for (Character ch2 : instance0)
            {
                c[count++] = ch2;
                if(count%5==4) break;
            }
        }
        for(int i=0;i<c.length;i++)
        {
            assertEquals('A' + i, c[i]);
        }
        
        Generator<Character> instance1 = letters(26, 11);
        count = 0;
        c = new char[26];
        for (Character ch : instance1)
        {
            c[count++] = ch;
            for (Character ch2 : instance1)
            {
                c[count++] = ch2;
                if(count%5==4) break;
            }
        }
        for(int i=0;i<c.length;i++)
        {
            assertEquals('A' + i, c[i]);
        }
    }
}
