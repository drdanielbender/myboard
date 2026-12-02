/*
 * Copyright (C) 2026 Myboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.teamknowledge.myboard.llm;

import de.teamknowledge.myboard.llm.IMyboardLlmCallback;

interface IMyboardLlmService {
    boolean loadModel(String modelPath, int nCtx, int nThreads, boolean useMmap);
    void unloadModel();
    void clearKvCache();
    String getModelInfo();
    boolean isModelLoaded();
    String[] predictNextWords(String contextUtf8, int maxWords, int maxSubwordsPerWord);
    String[] predictPrefixWords(String contextBeforeWordUtf8, String prefixUtf8, int maxWords, int maxSubwordsPerWord);
    float[] scoreCandidates(String contextBeforeWordUtf8, in String[] candidates);
    void notifyIdle(long unloadDelayMs);
    void cancelIdleUnload();
    void registerCallback(IMyboardLlmCallback callback);
}
