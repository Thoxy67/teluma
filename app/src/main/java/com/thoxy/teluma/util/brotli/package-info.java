/* Copyright 2015 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT
*/

/**
 * Google's reference Brotli decoder for Java (org.brotli.dec), from https://github.com/google/brotli
 * tag v1.1.0, java/org/brotli/dec; licence in docs/licenses/Brotli-LICENSE.txt.
 *
 * Changes for Teluma: the package name, and Dictionary loads DictionaryData by a class reference
 * instead of a name built at run time, so that R8 keeps it.
 */
package com.thoxy.teluma.util.brotli;
