/*
 * !++
 * QDS - Quick Data Signalling Library
 * !-
 * Copyright (C) 2002 - 2026 Devexperts LLC
 * !-
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * http://mozilla.org/MPL/2.0/.
 * !__
 */
package com.dxfeed.schedule;

import com.devexperts.annotation.Experimental;
import com.devexperts.annotation.Internal;
import com.devexperts.io.ByteArrayInput;
import com.devexperts.io.StreamCompression;
import com.devexperts.io.URLInputStream;
import com.devexperts.logging.Logging;
import com.devexperts.util.DayUtil;
import com.devexperts.util.IndexedSet;
import com.devexperts.util.IndexerFunction;
import com.devexperts.util.LogUtil;
import com.devexperts.util.LongHashMap;
import com.devexperts.util.LongHashSet;
import com.devexperts.util.MathUtil;
import com.devexperts.util.QuickSort;
import com.devexperts.util.SynchronizedIndexedSet;
import com.devexperts.util.SystemProperties;
import com.devexperts.util.TimeFormat;
import com.devexperts.util.TimePeriod;
import com.devexperts.util.TimeUtil;
import com.dxfeed.ipf.InstrumentProfile;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.PrimitiveIterator;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <b>Schedule</b> class provides API to retrieve and explore trading schedules of different exchanges
 * and different classes of financial instruments. Each instance of schedule covers separate trading schedule
 * of some class of instruments, i.e. NYSE stock trading schedule or CME corn futures trading schedule.
 * Each schedule splits entire time scale into separate {@link Day days} that are aligned to the specific
 * trading hours of covered trading schedule.
 */
public final class Schedule {
    private static final Logging log = Logging.getLogging(Schedule.class);

    private static final ErrorHandler LENIENT = log::warn;

    private static final String CACHE_LIMIT_PROPERTY = "com.dxfeed.schedule.cache";
    private static final String DOWNLOAD_PROPERTY = "com.dxfeed.schedule.download";
    private static final String DOWNLOAD_AUTO = "http://downloads.dxfeed.com/schedule/schedule.zip,1d";

    // ========== Constants and Instance Lookup ==========

    /**
     * Default Schedule for UTC timezone (5-day week with no holidays).
     */
    public static final Schedule UTC;

    /**
     * Default Schedule for NYSE exchange.
     */
    public static final Schedule NYSE;

    private static final Set<String> KNOWN_PROP_KEYS = Collections.unmodifiableSet(IndexedSet.of(
        "name", "tz", "hd", "sd", "sds", "hds", "td", "de", "rt"
    ));

    /**
     * Returns default schedule instance for specified instrument profile.
     *
     * @param profile instrument profile those schedule is requested
     * @return default schedule instance for specified instrument profile
     */
    public static Schedule getInstance(InstrumentProfile profile) {
        return getInstance(profile.getTradingHours());
    }

    /**
     * Returns default schedule instance for specified schedule definition.
     *
     * @param scheduleDefinition schedule definition of requested schedule
     * @return default schedule instance for specified schedule definition
     */
    public static Schedule getInstance(String scheduleDefinition) {
        int open = scheduleDefinition.indexOf('(', 0);
        int close = scheduleDefinition.indexOf(')', open + 1);
        if (open < 0 || close < 0)
            throw new IllegalArgumentException("broken schedule " + scheduleDefinition);
        int start = Math.max(scheduleDefinition.lastIndexOf(')', open - 1), scheduleDefinition.lastIndexOf(';', open - 1)) + 1;
        return getSchedule(scheduleDefinition.substring(start, close + 1));
    }

    /**
     * Returns schedule instance for specified instrument profile and trading venue.
     *
     * @param profile instrument profile those schedule is requested
     * @param venue trading venue those schedule is requested
     * @return schedule instance for specified instrument profile and trading venue
     */
    public static Schedule getInstance(InstrumentProfile profile, String venue) {
        String hours = profile.getTradingHours();
        for (int open = -1; (open = hours.indexOf('(', open + 1)) >= 0;) {
            int close = hours.indexOf(')', open + 1);
            if (close < 0)
                throw new IllegalArgumentException("broken schedule " + hours);
            int start = Math.max(hours.lastIndexOf(')', open - 1), hours.lastIndexOf(';', open - 1)) + 1;
            if (open - start == venue.length() && hours.regionMatches(start, venue, 0, venue.length()))
                return getSchedule(hours.substring(start, close + 1));
        }
        throw new NoSuchElementException("could not find schedule for trading venue " + venue + " in " + hours);
    }

    /**
     * Verifies a schedule definition against the current defaults and returns non-critical problems that
     * {@link #getInstance(String)} only logs, or an empty list. It throws an exception on a critical problem.
     * <p>
     * NOTE: It does not cache a schedule instance.
     *
     * @param scheduleDefinition schedule definition to verify
     * @throws IllegalArgumentException if {@link #getInstance(String)} rejects the schedule definition
     */
    @Experimental
    public static List<String> verifySchedule(String scheduleDefinition) {
        List<String> problems = new ArrayList<>();
        verifySchedule(scheduleDefinition, problems::add);
        return problems;
    }

    /**
     * Verifies a schedule definition against the current defaults and passes each problem that
     * {@link #getInstance(String)} only logs to the specified handler.
     *
     * @throws IllegalArgumentException if {@link #getInstance(String)} rejects the schedule definition
     */
    @Internal
    static void verifySchedule(String scheduleDefinition, ErrorHandler errorHandler) {
        new Schedule(scheduleDefinition, DEFAULTS, errorHandler);
    }

    /**
     * Returns trading venues for specified instrument profile.
     *
     * @param profile instrument profile those trading venues are requested
     * @return trading venues for specified instrument profile
     */
    public static List<String> getTradingVenues(InstrumentProfile profile) {
        List<String> venues = new ArrayList<>();
        Matcher m = VENUE_PATTERN.matcher(profile.getTradingHours());
        while (m.find())
            venues.add(m.group(1));
        return venues;
    }

    private static final Pattern VENUE_PATTERN = Pattern.compile("(\\w*)\\([^()]*\\)");

    // ========== Updating Defaults ==========

    private static String downloadURL;
    private static long downloadPeriod;
    private static Thread downloadThread;

    /**
     * Downloads defaults using specified download config and optionally start periodic download.
     * The specified config can be one of the following:<ul>
     * <li>"" or null - stop periodic download
     * <li>URL   - download once from specified URL and stop periodic download
     * <li>URL,period   - start periodic download from specified URL
     * <li>"auto"   - start periodic download from default location
     * </ul>
     *
     * @param downloadConfig download config
     */
    public static void downloadDefaults(String downloadConfig) {
        if (downloadConfig == null)
            downloadConfig = "";
        downloadConfig = downloadConfig.trim();
        if (downloadConfig.equalsIgnoreCase("auto"))
            downloadConfig = DOWNLOAD_AUTO;
        String[] config = downloadConfig.split(",");
        synchronized (Schedule.class) {
            downloadURL = config[0].trim().length() > 0 ? config[0].trim() : null;
            downloadPeriod = config.length >= 2 ? Math.max(TimePeriod.valueOf(config[1]).getTime(), 0) : 0;
            LockSupport.unpark(downloadThread);
            if (downloadPeriod > 0) {
                downloadThread = new Thread(Schedule::runDownload, "ScheduleDownloader");
                downloadThread.setDaemon(true);
                downloadThread.start();
            } else
                downloadThread = null;
        }
        doDownload();
    }

    private static void runDownload() {
        long next = 0;
        while (true) {
            try {
                long time = System.currentTimeMillis();
                long newNext;
                synchronized (Schedule.class) {
                    if (downloadURL == null || downloadPeriod == 0 || downloadThread != Thread.currentThread())
                        return;
                    newNext = time + (long) (downloadPeriod * (0.95 + 0.1 * Math.random()));
                }
                if (next == 0)
                    next = newNext;
                if (time < next) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(next - time));
                    continue;
                }
                next = newNext;
                doDownload();
            } catch (Throwable t) {
                log.error("Unexpected error", t);
            }
        }
    }

    private static void doDownload() {
        String url = downloadURL; // Atomic read.
        if (url == null)
            return;
        byte[] data;
        try {
            data = URLInputStream.readBytes(url);
        } catch (Throwable t) {
            log.error("Failed to download schedule defaults from " + LogUtil.hideCredentials(url), t);
            return;
        }
        try (InputStream in = StreamCompression.detectCompressionByHeaderAndDecompress(new ByteArrayInput(data))) {
            String result = setDefaults(in);
            log.info("Downloaded schedule defaults from " + LogUtil.hideCredentials(url) + " - they are " + result);
        } catch (Throwable t) {
            log.error("Unexpected error", t);
        }
    }

    /**
     * Sets shared defaults that are used by individual schedule instances.
     *
     * @param data content of default data
     * @throws IOException  If an I/O error occurs
     */
    public static void setDefaults(byte[] data) throws IOException {
        try (InputStream in = StreamCompression.detectCompressionByHeaderAndDecompress(new ByteArrayInput(data))) {
            setDefaults(in);
        }
    }

    /**
     * Verifies defaults without setting them and returns non-critical problems that {@link #setDefaults(byte[])}
     * only logs, or an empty list. It throws an exception on a critical problem.
     *
     * @param data content of default data, optionally compressed
     * @throws IOException If an I/O error occurs during reading or decompression
     * @throws IllegalArgumentException if {@link #setDefaults(byte[])} rejects the defaults
     */
    @Experimental
    public static List<String> verifyDefaults(byte[] data) throws IOException {
        List<String> problems = new ArrayList<>();
        try (InputStream in = StreamCompression.detectCompressionByHeaderAndDecompress(new ByteArrayInput(data))) {
            parseDefaults(in, problems::add);
        }
        return problems;
    }

    // ========== Instance API ==========

    /**
     * Returns session that contains specified time.
     * This method will throw {@link IllegalArgumentException} if specified time
     * falls outside of valid date range from 0001-01-02 to 9999-12-30.
     *
     * @param time the time to search for
     * @return session that contains specified time
     * @throws IllegalArgumentException if specified time falls outside of valid date range
     */
    public Session getSessionByTime(long time) {
        return getDayByTime(time).getSessionByTime(time);
    }

    /**
     * Returns day that contains specified time.
     * This method will throw {@link IllegalArgumentException} if specified time
     * falls outside of valid date range from 0001-01-02 to 9999-12-30.
     *
     * @param time the time to search for
     * @return day that contains specified time
     * @throws IllegalArgumentException if specified time falls outside of valid date range
     */
    public Day getDayByTime(long time) {
        checkRange("time", time, MIN_TIME, MAX_TIME);
        usageCounter.incrementAndGet();
        // Calculate approximate dayId and locate proper Day.
        Day d = getDay((int) MathUtil.div(time + rawOffset - dayOffset, DAY_LENGTH));
        while (d.getStartTime() > time)
            d = getDay(d.getDayId() - 1);
        while (d.getEndTime() <= time)
            d = getDay(d.getDayId() + 1);
        return d;
    }

    /**
     * Returns day for specified day identifier.
     * This method will throw {@link IllegalArgumentException} if specified day identifier
     * falls outside of valid date range from 0001-01-02 to 9999-12-30.
     *
     * @param dayId day identifier to search for
     * @return day for specified day identifier
     * @throws IllegalArgumentException if specified day identifier falls outside of valid date range
     * @see Day#getDayId()
     */
    public Day getDayById(int dayId) {
        checkRange("dayId", dayId, MIN_ID, MAX_ID);
        usageCounter.incrementAndGet();
        return getDay(dayId);
    }

    /**
     * Returns day for specified year, month and day numbers.
     * Year, month, and day numbers shall be decimally packed in the following way:
     * <pre>YearMonthDay = year * 10000 + month * 100 + day</pre>
     * For example, September 28, 1977 has value 19770928.
     * <p>
     * If specified day does not exist then this method returns day with
     * the lowest valid YearMonthDay that is greater than specified one.
     * This method will throw {@link IllegalArgumentException} if specified year, month and day numbers
     * fall outside of valid date range from 0001-01-02 to 9999-12-30.
     *
     * @param yearMonthDay year, month and day numbers to search for
     * @return day for specified year, month and day numbers
     * @throws IllegalArgumentException if specified year, month and day numbers fall outside of valid date range
     * @see Day#getYearMonthDay()
     */
    @SuppressWarnings("UnusedDeclaration")
    public Day getDayByYearMonthDay(int yearMonthDay) {
        checkRange("yearMonthDay", yearMonthDay, MIN_YMD, MAX_YMD);
        usageCounter.incrementAndGet();

        // Try direct approach - works for fully correct cached days.
        Day d = ymdCache.getByKey(yearMonthDay);
        if (d != null) {
            d.usageCounter = usageCounter.get();
            return d;
        }

        // Disassemble and normalize (roughly) date.
        int year = yearMonthDay / 10000;
        int month = yearMonthDay / 100 % 100;
        int day = yearMonthDay % 100;
        if (day > 31) {
            month++;
            day = 1;
        } else if (day < 1)
            day = 1;
        if (month > 12) {
            year++;
            month = day = 1;
        } else if (month < 1)
            month = day = 1;

        // Try corrected date - works for partially correct cached days.
        d = ymdCache.getByKey(year * 10000 + month * 100 + day);
        if (d != null) {
            d.usageCounter = usageCounter.get();
            return d;
        }

        // Calculate approximate dayId and locate proper Day.
        d = getDay(DayUtil.getDayIdByYearMonthDay(year, month, day));
        while (d.getYearMonthDay() > yearMonthDay)
            d = getDay(d.getDayId() - 1);
        while (d.getYearMonthDay() < yearMonthDay)
            d = getDay(d.getDayId() + 1);

        return d;
    }

    /**
     * Returns session that is nearest to the specified time and that is accepted by specified filter.
     * This method will throw {@link IllegalArgumentException} if specified time
     * falls outside of valid date range from 0001-01-02 to 9999-12-30.
     * If no sessions acceptable by specified filter are found within one year this method will throw {@link NoSuchElementException}.
     * <p>
     * To find nearest trading session of any type use this code:
     * <pre>session = schedule.getNearestSessionByTime(time, SessionFilter.TRADING);</pre>
     * To find nearest regular trading session use this code:
     * <pre>session = schedule.getNearestSessionByTime(time, SessionFilter.REGULAR);</pre>
     *
     * @param time the time to search for
     * @param filter the filter to test sessions
     * @return session that is nearest to the specified time and that is accepted by specified filter
     * @throws IllegalArgumentException if specified time falls outside of valid date range
     * @throws NoSuchElementException if no such day was found within one year
     */
    public Session getNearestSessionByTime(long time, SessionFilter filter) {
        Session session = findNearestSessionByTime(time, filter);
        if (session != null)
            return session;
        throw new NoSuchElementException("could not find session nearest to " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(time) + " for " + filter);
    }

    /**
     * Returns session that is nearest to the specified time and that is accepted by specified filter.
     * This method will throw {@link IllegalArgumentException} if specified time
     * falls outside of valid date range from 0001-01-02 to 9999-12-30.
     * If no sessions acceptable by specified filter are found within one year this method will return <b>null</b>.
     * <p>
     * To find nearest trading session of any type use this code:
     * <pre>session = schedule.findNearestSessionByTime(time, SessionFilter.TRADING);</pre>
     * To find nearest regular trading session use this code:
     * <pre>session = schedule.findNearestSessionByTime(time, SessionFilter.REGULAR);</pre>
     *
     * @param time the time to search for
     * @param filter the filter to test sessions
     * @return session that is nearest to the specified time and that is accepted by specified filter
     * @throws IllegalArgumentException if specified time falls outside of valid date range
     */
    public Session findNearestSessionByTime(long time, SessionFilter filter) {
        Session session = getSessionByTime(time);
        if (filter.accept(session))
            return session;
        Session prev = session.findPrevSession(filter);
        Session next = session.findNextSession(filter);
        if (prev == null)
            return next;
        if (next == null)
            return prev;
        return time - prev.getEndTime() < next.getStartTime() - time ? prev : next;
    }

    /**
     * Returns name of this schedule.
     *
     * @return name of this schedule
     */
    public String getName() {
        return name;
    }

    /**
     * Returns the string used to define this schedule instance (see {@link Schedule#getSchedule})
     *
     * @return schedule definition string
     * @see Schedule#getSchedule
     */
    public String getDefinition() {
        return def;
    }

    /**
     * Returns time zone in which this schedule is defined.
     *
     * @return time zone in which this schedule is defined
     */
    public TimeZone getTimeZone() {
        return (TimeZone) calendar.getTimeZone().clone();
    }

    public String toString() {
        return "Schedule{" + def + "}";
    }

    // ========== Implementation Details ==========

    private static final int CACHE_LIMIT = SystemProperties.getIntProperty(CACHE_LIMIT_PROPERTY, 25000, 100, 100000);
    private static final int CACHE_RETAIN = CACHE_LIMIT - CACHE_LIMIT / 4;
    private static final long DAY_LENGTH = 24 * 3600 * 1000;
    private static final int MIN_YMD = 10103;
    private static final int MAX_YMD = 99991229;
    private static final int MIN_ID = DayUtil.getDayIdByYearMonthDay(MIN_YMD / 10000, MIN_YMD / 100 % 100, MIN_YMD % 100);
    private static final int MAX_ID = DayUtil.getDayIdByYearMonthDay(MAX_YMD / 10000, MAX_YMD / 100 % 100, MAX_YMD % 100);
    private static final long MIN_TIME = MIN_ID * DAY_LENGTH;
    private static final long MAX_TIME = MAX_ID * DAY_LENGTH + DAY_LENGTH;

    /**
     * Checks date range and throws exception with proper error message.
     */
    private static void checkRange(String name, long value, long min, long max) {
        if (value < min || value > max)
            throw new IllegalArgumentException("specified " + name + " falls outside of valid date range (from 0001-01-02 to 9999-12-30): " + value);
    }

    /**
     * Returns ordinal day number in the week starting with <b>1=Monday</b> and ending with <b>7=Sunday</b>.
     */
    static int dayOfWeek(int dayId) {
        return (dayId % 7 + 10) % 7 + 1; // 1=Monday, 7=Sunday, protected from overflows and negative numbers
    }

    private static final Comparator<Day> USAGE_COMPARATOR = (d1, d2) -> Long.compare(d1.usageCounter, d2.usageCounter);

    private static final class TimeDef {
        final int day;
        final int hour;
        final int minute;
        final int second;

        TimeDef(TimeDef source, int dayShift) {
            day = source.day + dayShift;
            hour = source.hour;
            minute = source.minute;
            second = source.second;
        }

        // Expects "[+-]*hhmm(ss)?"
        TimeDef(String def, ErrorHandler errorHandler, String scheduleDefinition) {
            int d = 0;
            int i = 0;
            for (; i < def.length(); i++)
                if (def.charAt(i) == '+')
                    d++;
                else if (def.charAt(i) == '-')
                    d--;
                else
                    break;
            day = d;
            if (def.length() != i + 4 && def.length() != i + 6)
                throw new IllegalArgumentException("unmatched data in " + def + " in " + scheduleDefinition);
            hour = parse2(def, i);
            minute = parse2(def, i + 2);
            second = def.length() > i + 4 ? parse2(def, i + 4) : 0;
            if (hour == 24 && minute == 0 && second == 0) {
                errorHandler.report(
                    "Deprecated time spec " + def + " in " + scheduleDefinition + ". Preferred spec: +0000");
            } else if (hour >= 24 || minute >= 60 || second >= 60) {
                throw new IllegalArgumentException("illegal time " + def + " in " + scheduleDefinition);
            }
        }

        private int parse2(String s, int pos) {
            return (s.charAt(pos) - '0') * 10 + (s.charAt(pos + 1) - '0');
        }

        long offset() {
            return day * DAY_LENGTH + hour * 3600000 + minute * 60000 + second * 1000;
        }

        long get(Calendar calendar, long localTime) {
            calendar.setTimeInMillis(localTime);
            calendar.add(Calendar.DAY_OF_YEAR, day);
            calendar.set(Calendar.HOUR_OF_DAY, hour);
            calendar.set(Calendar.MINUTE, minute);
            calendar.set(Calendar.SECOND, second);
            calendar.set(Calendar.MILLISECOND, 0);
            return calendar.getTime().getTime();
        }

        public int compareTo(TimeDef other) {
            if (day != other.day)
                return day - other.day;
            if (hour != other.hour)
                return hour - other.hour;
            if (minute != other.minute)
                return minute - other.minute;
            return second - other.second;
        }

        public String toString() {
            return day + ":" + hour + ":" + minute + ":" + second;
        }
    }

    private static final class SessionDef {
        final SessionType type;
        final TimeDef start;
        final TimeDef end;

        SessionDef(SessionType type, TimeDef start, TimeDef end) {
            this.type = type;
            this.start = start;
            this.end = end;
        }

        Session create(Day day, Calendar calendar, long time, long startShift, long endShift) {
            long start = this.start.get(calendar, time) + startShift;
            long end = this.end.get(calendar, time) + endShift;
            if (start > end)
                throw new IllegalArgumentException("start=" + start + " > end=" + end);
            return new Session(day, type, start, end);
        }

        boolean isTooShort(Calendar calendar, long time, long earlyClose) {
            return start.get(calendar, time) >= end.get(calendar, time) - earlyClose;
        }

        public String toString() {
            return type + "(" + start + "," + end + ")";
        }
    }

    private static final class DayDef {
        private static final Pattern GROUP_SEARCH = Pattern.compile("([a-zA-Z_]*)([^a-zA-Z_]+)");
        private static final Pattern MINUTE_SEARCH = Pattern.compile("([+-]*[0-9]{4})/?([+-]*[0-9]{4})");
        private static final Pattern MINUTE_MATCH = Pattern.compile("(" + MINUTE_SEARCH.pattern() + ")*");
        private static final Pattern SECOND_SEARCH = Pattern.compile("([+-]*[0-9]{6})/?([+-]*[0-9]{6})");
        private static final Pattern SECOND_MATCH = Pattern.compile("(" + SECOND_SEARCH.pattern() + ")*");

        final TimeDef dayStart;
        final TimeDef dayEnd;
        final TimeDef resetTime;
        final SessionDef[] sessions;

        DayDef(TimeDef dayStart, TimeDef dayEnd, TimeDef resetTime, String def, ErrorHandler errorHandler,
            String scheduleDefinition)
        {
            List<SessionDef> s = new ArrayList<>();
            Matcher m = GROUP_SEARCH.matcher(def);
            int matched = 0;
            while (m.find()) {
                if (matched == m.start())
                    matched = m.end();
                String key = m.group(1);
                if (key.equalsIgnoreCase("rt")) {
                    resetTime = new TimeDef(m.group(2), errorHandler, scheduleDefinition);
                } else {
                    SessionType type =
                        key.equalsIgnoreCase("d") ? SessionType.NO_TRADING :
                        key.equalsIgnoreCase("p") ? SessionType.PRE_MARKET :
                        key.equalsIgnoreCase("r") ? SessionType.REGULAR :
                        key.equalsIgnoreCase("a") ? SessionType.AFTER_MARKET :
                        key.equalsIgnoreCase("") ? SessionType.REGULAR :
                        null;
                    if (type == null)
                        throw new IllegalArgumentException("unknown session type in " + def + " in " + scheduleDefinition);
                    Matcher mm =
                        MINUTE_MATCH.matcher(m.group(2)).matches() ? MINUTE_SEARCH.matcher(m.group(2)) :
                        SECOND_MATCH.matcher(m.group(2)).matches() ? SECOND_SEARCH.matcher(m.group(2)) :
                        null;
                    if (mm == null)
                        throw new IllegalArgumentException("unmatched data in " + def + " in " + scheduleDefinition);
                    while (mm.find()) {
                        TimeDef td1 = new TimeDef(mm.group(1), errorHandler, scheduleDefinition);
                        TimeDef td2 = new TimeDef(mm.group(2), errorHandler, scheduleDefinition);
                        if (td1.compareTo(td2) > 0) {
                            throw new IllegalArgumentException(
                                "illegal session period " + mm.group() + " in " + def + " in " + scheduleDefinition);
                        }
                        if (type == SessionType.NO_TRADING) {
                            dayStart = td1;
                            dayEnd = td2;
                        } else {
                            s.add(new SessionDef(type, td1, td2));
                        }
                        type = SessionType.REGULAR;
                    }
                }
            }
            if (matched != def.length())
                throw new IllegalArgumentException("unmatched data in " + def + " in " + scheduleDefinition);
            if (resetTime == null)
                resetTime = dayStart;
            boolean emptyDay = dayStart.compareTo(dayEnd) == 0;
            // in empty (zero-length) days resetTime should be equal to dayStart and dayEnd
            boolean resetTimeOutOfBound = resetTime.compareTo(dayStart) < 0 ||
                (emptyDay ? resetTime.compareTo(dayEnd) > 0 : resetTime.compareTo(dayEnd) >= 0);
            if (resetTimeOutOfBound) {
                throw new IllegalArgumentException("illegal reset time " + resetTime +
                    " for " + dayStart + " and " + dayEnd + " in " + scheduleDefinition);
            }
            this.dayStart = dayStart;
            this.dayEnd = dayEnd;
            this.resetTime = resetTime;
            if (s.isEmpty()) {
                s.add(new SessionDef(SessionType.NO_TRADING, dayStart, dayEnd));
            } else {
                for (int i = 1; i < s.size(); i++) { // Note: size() changes dynamically in fillGap()
                    fillGap(s, i, s.get(i - 1).end, s.get(i).start, scheduleDefinition);
                }
                fillGap(s, 0, dayStart, s.get(0).start, scheduleDefinition);
                fillGap(s, s.size(), s.get(s.size() - 1).end, dayEnd, scheduleDefinition);
            }
            sessions = s.toArray(new SessionDef[s.size()]);
        }

        private static void fillGap(List<SessionDef> s, int index, TimeDef start, TimeDef end,
            String scheduleDefinition)
        {
            if (start.compareTo(end) > 0) {
                throw new IllegalArgumentException("Illegal session order at " + index +
                    " for " + start + " and " + end + " in " + scheduleDefinition);
            }
            if (start.compareTo(end) < 0)
                s.add(index, new SessionDef(SessionType.NO_TRADING, start, end));
        }

        boolean isTrading() {
            for (SessionDef session : sessions) {
                if (session.type != SessionType.NO_TRADING)
                    return true;
            }
            return false;
        }
    }

    // Generic strategy pattern is "name[params]", where name is alpha string and params shall start with non-alpha.
    private static final Pattern STRATEGY_PATTERN = Pattern.compile("([a-zA-Z_]+)([^a-zA-Z_].*)?");
    private static final Pattern SDS_EC_PATTERN = Pattern.compile("ec([0-9]{4})");
    private static final Pattern HDS_JNTD_PATTERN = Pattern.compile("jntd([0-9])");

    private static Matcher getStrategy(Map<String, String> props, String key, String name, Pattern pattern,
        ErrorHandler errorHandler, String scheduleDefinition)
    {
        String value = props.get(key);
        if (value == null || value.isEmpty())
            return null;
        Matcher m = STRATEGY_PATTERN.matcher(value);
        if (m.matches()) {
            if (!m.group(1).equals(name)) {
                // In case of unknown strategy - log it and ignore it as if none were specified. For compatibility.
                // Once several different strategies are supported - this warning shall be moved elsewhere
                // or method signature shall be changed to avoid misreporting of "unknown" strategy.
                errorHandler.report("Unknown " + key + " strategy " + m.group(1) + " in " + scheduleDefinition);
                return null;
            }
            Matcher result = pattern.matcher(value);
            if (result.matches())
                return result;
            // If strategy does not match specified pattern - fall through to throw exception below.
        }
        // If property does not match neither generic strategy pattern nor specific strategy pattern - throw exception.
        throw new IllegalArgumentException("broken " + key + " strategy in " + scheduleDefinition);
    }

    final String def;
    private String name;
    private Calendar calendar;
    private long rawOffset;
    private long dayOffset;

    private LongHashSet holidays;
    private LongHashSet shortdays;
    private long earlyClose;
    private int joinNextTradingDay;
    private DayDef[] weekDays;
    private LongHashMap<DayStrategy> dayOverrides;

    private final Object lock = new Object();
    private final IndexedSet<Integer, Day> idCache = IndexedSet.createInt(Day::getDayId);
    private final IndexedSet<Integer, Day> ymdCache = IndexedSet.createInt(Day::getYearMonthDay);

    private final AtomicLong creationCounter = new AtomicLong();
    private final AtomicLong usageCounter = new AtomicLong();

    private final ErrorHandler errorHandler;

    private Schedule(String def) {
        this(def, DEFAULTS, LENIENT); // Atomic volatile read.
    }

    private Schedule(String def, Defaults defaults, ErrorHandler errorHandler) {
        if (!VENUE_PATTERN.matcher(def).matches())
            throw new IllegalArgumentException("broken schedule " + def);
        this.def = def;
        this.errorHandler = errorHandler;
        init(defaults);
    }

    private void init(Defaults defaults) {
        String venue = def.substring(0, def.indexOf('('));
        Map<String, String> props = new BumpingLinkedHashMap<>();
        if (defaults.venues.containsKey(venue))
            props.putAll(defaults.venues.get(venue));
        props.putAll(readProps(def.substring(def.indexOf('(') + 1, def.length() - 1), errorHandler, def));
        String name = props.get("name");
        if (name == null)
            name = venue;
        String tz = props.get("tz");
        if (tz == null || tz.isEmpty())
            throw new IllegalArgumentException("Missing time zone in " + def);
        TimeZone timeZone;
        try {
            timeZone = TimeUtil.getTimeZone(tz);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown time zone in " + def + ": " + tz);
        }
        LongHashSet holidays = readDays("holiday", defaults.holidays, props.get("hd"), errorHandler);
        LongHashSet shortdays = readDays("short", defaults.shortdays, props.get("sd"), errorHandler);
        Matcher ec = getStrategy(props, "sds", "ec", SDS_EC_PATTERN, errorHandler, def);
        long earlyClose = ec == null ? 0 : new TimeDef(ec.group(1), errorHandler, def).offset();
        Matcher jntd = getStrategy(props, "hds", "jntd", HDS_JNTD_PATTERN, errorHandler, def);
        int joinNextTradingDay = jntd == null ? 0 : Integer.parseInt(jntd.group(1));
        String td = props.get("td");
        if (td == null)
            td = "12345";
        String de = props.get("de");
        if (de == null)
            de = "+0000";
        String rt = props.get("rt");

        TimeDef dayEnd = new TimeDef(de, errorHandler, def);
        TimeDef dayStart = new TimeDef(dayEnd, -1);
        TimeDef resetTime = rt == null ? null : new TimeDef(rt, errorHandler, def);
        DayDef[] weekDays = new DayDef[9];
        for (int i = 0; i <= 8; i++) {
            String s = props.get(String.valueOf(i));
            if (s != null)
                weekDays[i] = new DayDef(dayStart, dayEnd, resetTime, s, errorHandler, def);
        }
        if (weekDays[8] == null) {
            DayDef d0 = weekDays[0];
            weekDays[8] = d0 == null ? new DayDef(dayStart, dayEnd, resetTime, "", errorHandler, def) :
                new DayDef(d0.dayStart, d0.dayEnd, d0.resetTime, "", errorHandler, def);
        }
        for (int i = 1; i <= 7; i++) {
            if (weekDays[i] == null) {
                weekDays[i] = weekDays[td.indexOf('0' + i) >= 0 ? 0 : 8];
                if (weekDays[i] == null)
                    throw new IllegalArgumentException("Incomplete schedule in " + def);
            }
        }

        LongHashMap<DayStrategy> dayStrategies =
            buildDayStrategies(defaults, props, shortdays, weekDays, dayStart, dayEnd, resetTime, earlyClose);

        synchronized (lock) {
            this.name = name;
            this.calendar = Calendar.getInstance(timeZone);
            this.rawOffset = calendar.getTimeZone().getRawOffset();
            this.dayOffset = dayStart.offset();
            this.holidays = holidays;
            this.shortdays = shortdays;
            this.earlyClose = earlyClose;
            this.joinNextTradingDay = joinNextTradingDay;
            this.weekDays = weekDays;
            this.dayOverrides = dayStrategies;

            idCache.clear();
            ymdCache.clear();

            checkEarlyClose();
        }
    }

    private LongHashMap<DayStrategy> buildDayStrategies(Defaults defaults, Map<String, String> props,
        LongHashSet shortDays, DayDef[] weekDays, TimeDef dayStart, TimeDef dayEnd, TimeDef resetTime,
        long defaultEarlyClose)
    {
        LongHashMap<DayStrategy> dayStrategies = new LongHashMap<>();
        for (Map.Entry<String, String> e : props.entrySet()) {
            LongHashSet referencedDays;
            DayStrategy dayStrategy;
            if (isEightDigits(e.getKey())) {
                int yearMonthDay = checkYearMonthDay(e.getKey(), e.getKey());
                if (yearMonthDay < 0)
                    continue;
                referencedDays = new LongHashSet();
                referencedDays.add(yearMonthDay);
                dayStrategy = parseDayStrategyString("def:" + e.getValue(), dayStart, dayEnd, resetTime);
            } else if (e.getKey().startsWith("ds.")) {
                String key = e.getKey().substring(3);
                referencedDays = getReferencedDays(key, defaults);
                if (referencedDays.isEmpty())
                    continue;
                String value = e.getValue();
                dayStrategy = parseDayStrategyString(value, dayStart, dayEnd, resetTime);
            } else {
                continue;
            }

            for (PrimitiveIterator.OfLong iterator = referencedDays.longIterator(); iterator.hasNext(); ) {
                int yearMonthDay = (int) iterator.nextLong();
                DayStrategy ds =
                    populateDayStrategyWithDefaults(yearMonthDay, dayStrategy, shortDays, weekDays, defaultEarlyClose);
                dayStrategies.put(yearMonthDay, ds);
            }
        }
        if (dayStrategies.isEmpty())
            return EMPTY_MAP;
        return dayStrategies;
    }

    private static DayStrategy populateDayStrategyWithDefaults(int yearMonthDay, DayStrategy dayStrategy,
        LongHashSet shortdays, DayDef[] weekDays, long defaultEarlyClose)
    {
        DayStrategy ds = dayStrategy;
        if (ds.dayDef == null) {
            ds = ds.withDayDef(weekDays[dayOfWeek(DayUtil.getDayIdByYearMonthDay(yearMonthDay))]);
        }
        if (!ds.isEarlyClose && defaultEarlyClose != 0 && shortdays.contains(yearMonthDay)) {
            ds = ds.withEarlyClose(true).withEarlyCloseOffset(defaultEarlyClose);
        }
        return ds;
    }

    /**
     * Represents a strategy that modifies the default trading behavior for a specific calendar day.
     * <p>
     * A strategy can:
     * - Override the day with a custom DayDef ("defined")
     * - Mark the day as non-trading ("closed")
     * - Override a holiday to become a trading day ("normal")
     * - Shorten the last regular session for an early close ("early close")
     * <p>
     * Combinations are allowed:
     * - A day can be defined + early close
     * - A normal day can be early closed
     */
    private static class DayStrategy {
        private static final DayStrategy EMPTY = new DayStrategy(null, false, false, false, 0L);
        /** Default session definition for the day */
        public final DayDef dayDef;
        /** Forces a holiday day to be treated as a regular trading day */
        public final boolean isForcedTradingDay;
        /** Forces the day to be treated as a non-trading day */
        public final boolean isClosed;
        /** Enables shortening of the last regular session by the specified offset */
        public final boolean isEarlyClose;
        /** Offset (in milliseconds) to apply for early close. Ignored if isEarlyClose is false */
        public final long earlyCloseOffset;

        private DayStrategy(DayDef dayDef, boolean isForcedTradingDay, boolean isClosed, boolean isEarlyClose, long earlyCloseOffset) {
            this.dayDef = dayDef;
            this.isForcedTradingDay = isForcedTradingDay;
            this.isClosed = isClosed;
            this.isEarlyClose = isEarlyClose;
            this.earlyCloseOffset = earlyCloseOffset;
        }

        public DayStrategy withDayDef(DayDef dayDef) {
            if (this.dayDef == dayDef)
                return this;
            return new DayStrategy(dayDef, isForcedTradingDay, isClosed, isEarlyClose, earlyCloseOffset);
        }

        public DayStrategy withForcedTradingDay(boolean forced) {
            if (this.isForcedTradingDay == forced)
                return this;
            return new DayStrategy(dayDef, forced, isClosed, isEarlyClose, earlyCloseOffset);
        }

        public DayStrategy withClosed(boolean closed) {
            if (this.isClosed == closed)
                return this;
            return new DayStrategy(dayDef, isForcedTradingDay, closed, isEarlyClose, earlyCloseOffset);
        }

        public DayStrategy withEarlyClose(boolean earlyClose) {
            if (this.isEarlyClose == earlyClose)
                return this;
            return new DayStrategy(dayDef, isForcedTradingDay, isClosed, earlyClose, earlyCloseOffset);
        }

        public DayStrategy withEarlyCloseOffset(long offset) {
            if (this.earlyCloseOffset == offset)
                return this;
            return new DayStrategy(dayDef, isForcedTradingDay, isClosed, isEarlyClose, offset);
        }
    }

    /**
     * Parses a day strategy string like:
     *   "closed"
     *   "normal"
     *   "ec:1300"
     *   "def:r+09001200"
     *   or combinations like "def:r+09001200,ec:1130"
     * <p>
     * Valid parts:
     * - closed: no trading at all
     * - normal: treat as normal trading day (even if holiday/weekend)
     * - ec:HHMM: early close offset
     * - def:...: custom day definition
     * <p>
     * Unknown parts will be logged and ignored.
     * Conflicting parts will result in warnings and fallback logic.
     */
    private DayStrategy parseDayStrategyString(String rule, TimeDef dayStart, TimeDef dayEnd, TimeDef resetTime) {
        DayStrategy strategy = DayStrategy.EMPTY;

        for (String part : rule.split(",")) {
            if (part.equals("closed")) {
                if (strategy.dayDef != null || strategy.isEarlyClose) {
                    errorHandler.report("Day had day definition or early close offset but was changed to closed by " +
                        rule + " in " + def);
                    strategy = strategy.withDayDef(null).withEarlyClose(false).withEarlyCloseOffset(0);
                }
                strategy = strategy.withClosed(true);
            } else if (part.equals("normal")) {
                if (strategy.dayDef != null || strategy.isClosed) {
                    errorHandler.report("Day had day definition or was closed but was changed to normal by " +
                        rule + " in " + def);
                    strategy = strategy.withDayDef(null).withClosed(false);
                }
                strategy = strategy.withForcedTradingDay(true);
            } else if (part.startsWith("def:")) {
                if (strategy.isClosed || strategy.isForcedTradingDay) {
                    errorHandler.report("Day was closed or normal but was changed by day definition " +
                        rule + " in " + def);
                    strategy = strategy.withClosed(false).withForcedTradingDay(false);
                }
                strategy = strategy.withDayDef(
                    new DayDef(dayStart, dayEnd, resetTime, part.substring(4), errorHandler, def));
            } else if (part.startsWith("ec:")) {
                if (strategy.isClosed) {
                    errorHandler.report("Day was closed but was changed to trading by early close offset " +
                        rule + " in " + def);
                    strategy = strategy.withClosed(false);
                }
                strategy = strategy.withEarlyClose(true)
                    .withEarlyCloseOffset(new TimeDef(part.substring(3), errorHandler, def).offset());
            } else {
                errorHandler.report("Unknown day strategy part: " + part + " in " + def);
            }
        }

        return strategy;
    }

    private LongHashSet getReferencedDays(String key, Defaults defaults) {
        if (isEightDigits(key)) {
            int yearMonthDay = checkYearMonthDay(key, "ds." + key);
            if (yearMonthDay < 0)
                return EMPTY_SET;
            LongHashSet days = new LongHashSet();
            days.add(yearMonthDay);
            return days;
        } else {
            Map<String, LongHashSet> refs;
            if (key.startsWith("hd.")) {
                refs = defaults.holidays;
            } else if (key.startsWith("sd.")) {
                refs = defaults.shortdays;
            } else if (key.startsWith("xd.")) {
                refs = defaults.specialdays;
            } else {
                errorHandler.report("Unknown day reference ds." + key + " in " + def);
                return EMPTY_SET;
            }
            if (key.length() == 3)
                throw new IllegalArgumentException("Unknown day reference ds." + key + " in " + def);
            key = key.substring(3); // remove prefix "hd.", "sd." or "xd."
            LongHashSet ref = refs.get(key);
            if (ref == null)
                throw new IllegalArgumentException("Cannot find " + key + " day list when parsing " + def);

            return ref;
        }
    }

    /**
     * @return the date, or -1 if the month is invalid; an invalid month or day of month is reported
     */
    private int checkYearMonthDay(String digits, String key) {
        int yearMonthDay = parseYearMonthDay(digits);
        if (yearMonthDay < 0 || !hasValidDayOfMonth(yearMonthDay))
            errorHandler.report("Invalid day format: " + key + " in " + def);
        return yearMonthDay;
    }

    private static boolean isEightDigits(String s) {
        if (s.length() != 8)
            return false;
        for (int i = 0; i < 8; i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9')
                return false;
        }
        return true;
    }

    private static boolean hasValidDayOfMonth(int yearMonthDay) {
        int d = yearMonthDay % 100;
        return d >= 1 && d <= YearMonth.of(yearMonthDay / 10000, yearMonthDay / 100 % 100).lengthOfMonth();
    }

    private static int parseYearMonthDay(String s) {
        if (s.length() != 8) {
            return -1;
        }

        for (int i = 0; i < 8; i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') {
                return -1;
            }
        }

        // check valid month
        int m = (s.charAt(4) - '0') * 10 + (s.charAt(5) - '0');
        if (m < 1 || m > 12) {
            return -1;
        }

        return Integer.parseInt(s);
    }

    /**
     * Validates that all early-close days (from shortdays or day strategies)
     * have a last regular session long enough to apply the shift.
     * <p>
     * If the session is too short, the early close strategy is ignored (no early close applied).
     * Logs warnings for any invalid configuration.
     */
    private void checkEarlyClose() {
        if (earlyClose != 0) {
            for (PrimitiveIterator.OfLong it = shortdays.longIterator(); it.hasNext(); ) {
                long sd = it.nextLong();
                if (holidays.contains(sd) || dayOverrides.containsKey(sd))
                    continue;
                int dayId = DayUtil.getDayIdByYearMonthDay((int) sd);
                if (isTooShortForEarlyClose((int) sd, earlyClose, getDayDef(dayId, (int) sd)))
                    return;
            }
        }

        for (PrimitiveIterator.OfLong it = dayOverrides.longKeySet().longIterator(); it.hasNext(); ) {
            long yearMonthDay = it.nextLong();
            DayStrategy dayStrategy = dayOverrides.get(yearMonthDay);
            if (dayStrategy != null && dayStrategy.isEarlyClose) {
                if (isTooShortForEarlyClose((int) yearMonthDay, dayStrategy.earlyCloseOffset, dayStrategy.dayDef))
                    return;
            }
        }
    }

    private boolean isTooShortForEarlyClose(int yearMonthDay, long earlyCloseOffset, DayDef dayDef) {
        int dayId = DayUtil.getDayIdByYearMonthDay(yearMonthDay);
        int lastRegular = getLastRegularSessionIndex(dayDef);
        if (lastRegular < dayDef.sessions.length) {
            SessionDef session = dayDef.sessions[lastRegular];
            long time = getTimeByDayId(dayId);
            if (session.isTooShort(calendar, time, earlyCloseOffset)) {
                errorHandler.report("Last regular session of short day " + yearMonthDay +
                    " in " + def + " is too short for early close strategy. Day won't be shortened.");
                return true;
            }
        }
        return false;
    }

    private Day getDay(int dayId) {
        Day day = idCache.getByKey(dayId);
        if (day == null)
            synchronized (lock) {
                day = idCache.getByKey(dayId);
                if (day == null) {
                    checkCacheSize();
                    day = createDay(dayId);
                    idCache.put(day);
                    ymdCache.put(day);
                }
            }
        day.usageCounter = usageCounter.get();
        return day;
    }

    // GuardedBy: lock
    private void checkCacheSize() {
        if (idCache.size() < CACHE_LIMIT)
            return;
        Day[] days = idCache.toArray(new Day[idCache.size()]);
        QuickSort.sort(days, USAGE_COMPARATOR);
        for (int i = days.length - CACHE_RETAIN; --i >= 0;) {
            idCache.removeKey(days[i].getDayId());
            ymdCache.removeKey(days[i].getYearMonthDay());
        }
    }

    private long getTimeByDayId(int dayId) {
        return dayId * DAY_LENGTH - rawOffset + DAY_LENGTH / 2;
    }

    private void addTradingDaySessions(Day day, long time, DayStrategy dayStrategy, List<Session> sessions) {
        DayDef dayDef = dayStrategy.dayDef;
        if (dayStrategy.isClosed) {
            sessions.add(noTradingSession(day, dayDef.dayStart.get(calendar, time), dayDef.dayEnd.get(calendar, time)));
            return;
        }
        int lastRegular = (dayStrategy.isEarlyClose && dayStrategy.earlyCloseOffset != 0) ?
            getLastRegularSessionIndex(dayStrategy.dayDef) : dayDef.sessions.length;
        if (lastRegular < dayDef.sessions.length) {
            SessionDef session = dayDef.sessions[lastRegular];
            if (session.isTooShort(calendar, time, dayStrategy.earlyCloseOffset)) {
                // the last regular session is too short for the early close short day strategy-switch it off
                lastRegular = dayDef.sessions.length;
            }
        }
        long shift = -dayStrategy.earlyCloseOffset;
        for (int i = 0; i < dayDef.sessions.length; i++) {
            SessionDef session = dayDef.sessions[i];
            if (i < lastRegular)
                sessions.add(session.create(day, calendar, time, 0, 0));
            else if (i == lastRegular)
                sessions.add(session.create(day, calendar, time, 0, shift));
            else if (i < dayDef.sessions.length - 1)
                sessions.add(session.create(day, calendar, time, shift, shift));
            else
                sessions.add(session.create(day, calendar, time, shift, 0));
        }
        if (lastRegular == dayDef.sessions.length - 1) {
            long endTime = sessions.get(sessions.size() - 1).getEndTime();
            sessions.add(noTradingSession(day, endTime, endTime - shift));
        }
    }

    private int getEarliestTradingHolidayOffset(int dayId, int maxOffset) {
        int earliestOffset = -1;
        for (int offset = 1; offset <= maxOffset; offset++) {
            JntdDayMatch earliestTradingDay = classifyJntdCandidate(dayId - offset);
            if (earliestTradingDay == JntdDayMatch.TRADING) {
                // found true trading day - abort farther search and return best result
                return earliestOffset;
            }
            if (earliestTradingDay == JntdDayMatch.CANDIDATE) {
                // found candidate - update best result and look for even better one
                earliestOffset = offset;
            }
        }
        return earliestOffset;
    }

    private int getNextTradingDayOffset(int dayId, int maxOffset) {
        for (int offset = 0; offset <= maxOffset; offset++) {
            JntdDayMatch earliestTradingDay = classifyJntdCandidate(dayId + offset);
            if (earliestTradingDay == JntdDayMatch.TRADING) {
                return offset;
            }
        }
        return -1;
    }

    /**
     * This enum is used only for determining join-next-trading-day (jntd) behavior.
     */
    private enum JntdDayMatch {
        /** A regular trading day (not a holiday or closed override)  */
        TRADING,
        /** A holiday or override-closed day that has sessions (a potential jntd candidate) */
        CANDIDATE,
        /** A non-trading day that cannot be used for jntd logic */
        NONE
    }

    /**
     * Classifies a given calendar day as a trading day, jntd candidate, or none.
     * This classification is used only to determine join-next-trading-day (jntd) behavior.
     */
    private JntdDayMatch classifyJntdCandidate(int dayId) {
        int yearMonthDay = DayUtil.getYearMonthDayByDayId(dayId);

        boolean isHoliday = isHoliday(yearMonthDay);
        DayStrategy dayStrategy = dayOverrides.get(yearMonthDay);
        boolean closed = dayStrategy != null && dayStrategy.isClosed;
        boolean isTrading = getDayDef(dayId, yearMonthDay).isTrading();
        if (!isHoliday && !closed && isTrading) {
            // found true trading day - abort farther search and return best result
            return JntdDayMatch.TRADING;
        }
        if ((isHoliday || closed) && isTrading) {
            return JntdDayMatch.CANDIDATE;
        }

        return JntdDayMatch.NONE;
    }

    private DayDef getDayDef(int dayId, int yearMonthDay) {
        DayStrategy ds = dayOverrides.get(yearMonthDay);
        if (ds == null)
            return weekDays[dayOfWeek(dayId)];
        return ds.dayDef;
    }

    private void createJntdDays(int startDayId, int endDayId) {
        int startYearMonthDay = DayUtil.getYearMonthDayByDayId(startDayId);
        int endYearMonthDay = DayUtil.getYearMonthDayByDayId(endDayId);

        DayStrategy startDayStrategy = getDayStrategy(startDayId, startYearMonthDay, false);
        DayStrategy endDayStrategy = getDayStrategy(endDayId, endYearMonthDay, false);
        DayDef startDef = startDayStrategy.dayDef;

        // create all initial empty days
        long startDayTime = getTimeByDayId(startDayId);
        long startTime = startDef.dayStart.get(calendar, startDayTime);
        for (int dayId = startDayId; dayId < endDayId; dayId++) {
            int yearMonthDay = DayUtil.getYearMonthDayByDayId(dayId);
            Day day = new Day(this, dayId, yearMonthDay, isHoliday(yearMonthDay), shortdays.contains(yearMonthDay), startTime);
            day.setSessions(Collections.singletonList(noTradingSession(day, startTime, startTime)));
            idCache.put(day);
            ymdCache.put(day);
        }

        // create final trading day
        boolean isShortday = shortdays.contains(endYearMonthDay);
        long resetTime = startDef.resetTime.get(calendar, startDayTime);
        Day endDay = new Day(this, endDayId, endYearMonthDay, false, isShortday, resetTime);

        ArrayList<Session> sessions = new ArrayList<>();
        addTradingDaySessions(endDay, startDayTime, startDayStrategy, sessions);
        for (int dayId = startDayId + 1; dayId < endDayId; dayId++) {
            DayDef dayDef = getDayDef(dayId, DayUtil.getYearMonthDayByDayId(dayId));
            long time = getTimeByDayId(dayId);
            sessions.add(noTradingSession(endDay, dayDef.dayStart.get(calendar, time), dayDef.dayEnd.get(calendar, time)));
        }

        addTradingDaySessions(endDay, getTimeByDayId(endDayId), endDayStrategy, sessions);
        sessions.trimToSize();
        endDay.setSessions(Collections.unmodifiableList(sessions));

        idCache.put(endDay);
        ymdCache.put(endDay);
    }

    private static Session noTradingSession(Day day, long startTime, long endTime) {
        return new Session(day, SessionType.NO_TRADING, startTime, endTime);
    }

    private boolean isHoliday(int yearMonthDay) {
        return holidays.contains(yearMonthDay);
    }

    // GuardedBy: lock
    private Day createDay(int dayId) {
        creationCounter.incrementAndGet();

        if (joinNextTradingDay != 0) {
            int tradingOffset = getNextTradingDayOffset(dayId, joinNextTradingDay);
            if (tradingOffset >= 0) {
                int endDayId = dayId + tradingOffset;
                int earliestOffset = getEarliestTradingHolidayOffset(endDayId, joinNextTradingDay);
                if (earliestOffset >= tradingOffset) {
                    createJntdDays(endDayId - earliestOffset, endDayId);
                    return idCache.getByKey(dayId);
                }
            }
        }

        long time = getTimeByDayId(dayId);
        int yearMonthDay = DayUtil.getYearMonthDayByDayId(dayId);
        boolean isHoliday = isHoliday(yearMonthDay);
        boolean isShortDay = shortdays.contains(yearMonthDay);
        DayStrategy dayStrategy = getDayStrategy(dayId, yearMonthDay, true);
        Day day = new Day(this, dayId, yearMonthDay, isHoliday, isShortDay, dayStrategy.dayDef.resetTime.get(calendar, time));

        ArrayList<Session> sessions = new ArrayList<>();
        addTradingDaySessions(day, time, dayStrategy, sessions);
        sessions.trimToSize();
        day.setSessions(Collections.unmodifiableList(sessions));

        return day;
    }

    /**
     * Returns the effective strategy for a given calendar day, combining:
     * - Default weekday-based schedule
     * - Holiday and short day overrides
     * - Explicit ds. overrides
     * <p>
     * If {@code forceClosedHoliday} is true, holidays are treated as fully closed,
     * unless the strategy explicitly marks the day as {@code isForcedTradingDay}.
     */
    private DayStrategy getDayStrategy(int dayId, int yearMonthDay, boolean forceClosedHoliday) {
        DayStrategy base = getBaseStrategyForDate(dayId, yearMonthDay);
        return applyForceHolidayClose(yearMonthDay, base, forceClosedHoliday);
    }

    /**
     * Returns base strategy for a date, without applying holiday overrides.
     * Includes default weekday definition, and any ds.-based override.
     */
    private DayStrategy getBaseStrategyForDate(int dayId, int yearMonthDay) {
        DayStrategy override = dayOverrides.get(yearMonthDay);
        if (override != null)
            return override;

        DayStrategy strategy = DayStrategy.EMPTY.withDayDef(weekDays[dayOfWeek(dayId)]);

        if (earlyClose != 0 && shortdays.contains(yearMonthDay)) {
            strategy = strategy.withEarlyClose(true).withEarlyCloseOffset(earlyClose);
        }

        return strategy;
    }

    /**
     * Applies forced closure if the day is a holiday and strategy doesn't explicitly override it.
     */
    private DayStrategy applyForceHolidayClose(int yearMonthDay, DayStrategy strategy, boolean forceClosedHoliday) {
        if (forceClosedHoliday && isHoliday(yearMonthDay) && !strategy.isForcedTradingDay && !strategy.isClosed) {
            return strategy.withClosed(true);
        }
        return strategy;
    }

    private static int getLastRegularSessionIndex(DayDef def) {
        for (int i = def.sessions.length - 1; i >= 0; i--) {
            if (def.sessions[i].type == SessionType.REGULAR)
                return i;
        }
        return def.sessions.length;
    }

    private static final LongHashSet EMPTY_SET = new LongHashSet();
    private static final LongHashMap<DayStrategy> EMPTY_MAP = new LongHashMap<>();

    /**
     * Receives the problems that do not prevent creating a schedule or loading defaults.
     */
    @Internal
    @FunctionalInterface
    interface ErrorHandler {
        /**
         * Invoked when schedule definition or defaults processing finds a recoverable problem;
         * if method returns without exception, processing continues as if the problematic element were absent or valid
         */
        void report(String message);
    }

    private static class Defaults {
        long date;

        final Map<String, LongHashSet> holidays = new HashMap<>();
        final Map<String, LongHashSet> shortdays = new HashMap<>();
        final Map<String, LongHashSet> specialdays = new HashMap<>();
        final Map<String, LinkedHashMap<String, String>> venues = new HashMap<>();

        Defaults() {}
    }

    private static volatile Defaults DEFAULTS = new Defaults();

    private static final SynchronizedIndexedSet<String, Schedule> SCHEDULES =
        SynchronizedIndexedSet.create((IndexerFunction<String, Schedule>) schedule -> schedule.def);

    private static Schedule getSchedule(String def) {
        Schedule schedule = SCHEDULES.getByKey(def);
        if (schedule == null)
            schedule = SCHEDULES.putIfAbsentAndGet(new Schedule(def));
        return schedule;
    }

    static {
        try (InputStream in = Schedule.class.getResourceAsStream("schedule.properties")) {
            if (in != null)
                setDefaults(in);
        } catch (Throwable t) {
            log.error("Unexpected error", t);
        }
        downloadDefaults(SystemProperties.getProperty(DOWNLOAD_PROPERTY, null));

        UTC = Schedule.getInstance("UTC(tz=UTC;td=12345;de=+0000;0=0000+0000)");
        NYSE = Schedule.getInstance("XNYS()");
    }

    private static String setDefaults(InputStream in) throws IOException {
        Defaults newDef = parseDefaults(in, LENIENT);
        Defaults oldDef = DEFAULTS; // Atomic volatile read.
        if (newDef.date < oldDef.date)
            return "older than current - ignored";
        DEFAULTS = newDef; // Atomic volatile write.
        if (newDef.holidays.equals(oldDef.holidays) && newDef.shortdays.equals(oldDef.shortdays) &&
            newDef.venues.equals(oldDef.venues))
        {
            return "identical to current";
        }
        for (Schedule schedule : SCHEDULES) {
            try {
                schedule.init(newDef);
            } catch (Throwable t) {
                log.error("Unexpected error", t);
            }
        }
        return "newer than current - applied";
    }

    private static Defaults parseDefaults(InputStream in, ErrorHandler errorHandler) throws IOException {
        Defaults newDef = new Defaults();
        //noinspection IOResourceOpenedButNotSafelyClosed
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        for (String line; (line = br.readLine()) != null;) {
            while (line.endsWith("\\")) {
                line = line.substring(0, line.length() - 1);
                String nextLine = br.readLine();
                if (nextLine == null)
                    break;
                line = line + nextLine;
            }
            if (line.startsWith("date=")) {
                newDef.date = TimeFormat.GMT.parse(line.substring("date=".length())).getTime();
                continue;
            }
            int dot = line.indexOf('.');
            int eq = line.indexOf('=');
            if (line.isEmpty() || line.startsWith("#") || dot <= 0 || eq <= 0 || dot > eq)
                continue;
            String key = line.substring(0, eq);
            String subkey = key.substring(dot + 1);
            if (subkey.isEmpty())
                errorHandler.report("Empty name in " + line);
            String value = line.substring(eq + 1);
            if (key.startsWith("hd.")) {
                if (newDef.holidays.put(subkey, readDays("holiday", newDef.holidays, value, errorHandler)) != null)
                    throw new IllegalArgumentException("duplicate holiday list " + line);
            } else if (key.startsWith("sd.")) {
                if (newDef.shortdays.put(subkey, readDays("short", newDef.shortdays, value, errorHandler)) != null)
                    throw new IllegalArgumentException("duplicate short day list " + line);
            } else if (key.startsWith("xd.")) {
                LongHashSet days = readDays("special", newDef.specialdays, value, errorHandler);
                if (newDef.specialdays.put(subkey, days) != null)
                    throw new IllegalArgumentException("duplicate special day list " + line);
            } else if (key.startsWith("tv.")) {
                if (newDef.venues.put(subkey, readProps(value, errorHandler, value)) != null)
                    throw new IllegalArgumentException("duplicate venue " + line);
            }
        }
        // Validate each venue using simple un-cached schedule
        for (Map.Entry<String, LinkedHashMap<String, String>> e : newDef.venues.entrySet()) {
            // templates without own 0= are meant to be overridden
            new Schedule(e.getKey() + (e.getValue().containsKey("0") ? "()" : "(0=)"), newDef, errorHandler);
        }
        return newDef;
    }

    private static LongHashSet readDays(String dayType, Map<String, LongHashSet> refs, String list,
        ErrorHandler errorHandler)
    {
        if (list == null || list.isEmpty())
            return EMPTY_SET;
        LongHashSet days = new LongHashSet();
        LongHashSet ref = null;
        for (String s : list.split(",")) {
            if (s.isEmpty())
                continue;
            boolean minus = s.startsWith("-");
            boolean intersect = s.startsWith("*");
            if (minus || intersect)
                s = s.substring(1);
            ref = refs.get(s);
            if (ref == null) {
                try {
                    int d = parseYearMonthDay(s);
                    if (d < 0)
                        throw new IllegalArgumentException("Invalid day format: " + s + " when parsing " + list);
                    if (!hasValidDayOfMonth(d))
                        errorHandler.report("Invalid day format: " + s + " when parsing " + list);
                    if (minus) {
                        days.remove(d);
                    } else if (intersect) {
                        days.removeIf(day -> day != d);
                    } else {
                        days.add(d);
                    }
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("cannot find " + dayType +
                        " day list " + s + " when parsing " + list);
                }
            } else {
                if (minus) {
                    days.removeAll(ref);
                } else if (intersect) {
                    days.retainAll(ref);
                } else {
                    days.addAll(ref);
                }
            }
        }
        if (days.isEmpty())
            return EMPTY_SET;
        if (ref != null && ref.equals(days))
            return ref;
        return days;
    }

    private static LinkedHashMap<String, String> readProps(String props,
        ErrorHandler errorHandler, String scheduleDefinition)
    {
        LinkedHashMap<String, String> m = new BumpingLinkedHashMap<>();
        for (String s : props.split(";")) {
            String[] ss = s.split("=", -1);
            if (ss.length == 1 && !ss[0].isEmpty())
                errorHandler.report("Property " + ss[0] + " without '=' in " + scheduleDefinition);
            for (int i = 0; i < ss.length - 1; i++) {
                validateKey(ss[i], errorHandler, scheduleDefinition);
                m.put(ss[i], ss[ss.length - 1]);
            }
        }
        return m;
    }

    /**
     * LinkedHashMap variant that "bumps" a key on {@link #put(Object, Object)}
     * by removing and reinserting it so the key moves to the end (latest).
     * When reading schedule properties, we need to explicitly remove keys before update so that
     * the insertion and iteration order reflects the last-occurrence order.
     */
    private static class BumpingLinkedHashMap<K, V> extends LinkedHashMap<K, V> {
        @Override
        public V put(K key, V value) {
            V old = super.remove(key);
            super.put(key, value);
            return old;
        }

        @Override
        public void putAll(Map<? extends K, ? extends V> m) {
            for (Map.Entry<? extends K, ? extends V> e : m.entrySet()) {
                put(e.getKey(), e.getValue());
            }
        }
    }

    // Dates and ds. references are checked where they are used
    private static void validateKey(String key, ErrorHandler errorHandler, String scheduleDefinition) {
        if (key.isEmpty()) {
            errorHandler.report("Empty key in " + scheduleDefinition);
        } else if (containsWhitespace(key)) {
            errorHandler.report("Property key contains whitespace: " + key + " in " + scheduleDefinition);
        } else if (key.length() == 1) {
            char ch = key.charAt(0);
            if (ch < '0' || ch > '8')
                errorHandler.report("Suspicious one-symbol key " + key + " in " + scheduleDefinition);
        } else if (!KNOWN_PROP_KEYS.contains(key) && !key.startsWith("ds.") && !isEightDigits(key)) {
            errorHandler.report("Unknown key " + key + " in " + scheduleDefinition);
        }
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i)))
                return true;
        }
        return false;
    }
}
