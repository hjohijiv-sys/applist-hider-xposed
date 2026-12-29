package com.personal.applisthider;

/** Stateless argument extractors shared by framework hooks. */
final class ArgExtractors {
    private ArgExtractors() { }

    static String firstStringArg(Object[] args) {
            for (Object arg : args) {
                if (arg instanceof String) return (String) arg;
            }
            return null;
        }

    static Integer firstIntArg(Object[] args) {
            for (Object arg : args) {
                if (arg instanceof Integer) return (Integer) arg;
            }
            return null;
        }

    static Integer lastIntArg(Object[] args) {
            Integer result = null;
            for (Object arg : args) {
                if (arg instanceof Integer) result = (Integer) arg;
            }
            return result;
        }

    static Integer secondIntArg(Object[] args) {
            boolean sawFirst = false;
            for (Object arg : args) {
                if (!(arg instanceof Integer)) continue;
                if (!sawFirst) {
                    sawFirst = true;
                    continue;
                }
                return (Integer) arg;
            }
            return null;
        }
}
