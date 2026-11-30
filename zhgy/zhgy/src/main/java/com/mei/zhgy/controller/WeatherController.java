package com.mei.zhgy.controller;

import com.mei.zhgy.entity.AccumulatedTemperature;
import com.mei.zhgy.entity.Weather;
import com.mei.zhgy.mapper.FarmMapper;
import com.mei.zhgy.result.Result;
import com.mei.zhgy.service.AccumulatedTemperatureService;
import com.mei.zhgy.service.WeatherService;
import com.mei.zhgy.vo.AccumulatedTemperatureVO;
import com.mei.zhgy.vo.WeatherIntroResponseVO;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

@RestController
@Slf4j
@RequestMapping("/weather")
@Api(tags = "天气相关接口")
public class WeatherController {

    @Autowired
    private WeatherService weatherService;

    @Autowired
    private AccumulatedTemperatureService accumulatedTemperatureService;

    @Autowired
    private FarmMapper farmMapper;

    @GetMapping("/intro")
    @ApiOperation(value = "获取天气介绍信息")
    public Result<WeatherIntroResponseVO> getWeatherIntro(
            @RequestParam(required = false) Integer farmId,
            @RequestParam(required = false) String farmType) {

        log.info("获取天气介绍信息：农场ID={}, 农场类型={}", farmId, farmType);

        try {
            if (farmId == null && farmType == null) {
                return Result.error("请提供farmId或farmType参数");
            }
            String typeToUse = farmType;
            if (farmId != null) {
                typeToUse = farmMapper.getFarmTypeById(farmId);
            }
            if (typeToUse == null || typeToUse.isEmpty()) {
                return Result.error("无法确定农场类型");
            }

            List<List<WeatherIntroResponseVO.WeatherIntroItem>> intro = new ArrayList<>();
            for (int month = 0; month < 12; month++) {
                List<Weather> weatherList = weatherService.getByFarmIdAndMonth(farmId, month);
                if (weatherList.isEmpty()) {
                    weatherList = weatherService.getByFarmTypeAndMonth(typeToUse, month);
                }
                List<WeatherIntroResponseVO.WeatherIntroItem> monthItems = new ArrayList<>();
                for (Weather weather : weatherList) {
                    monthItems.add(WeatherIntroResponseVO.WeatherIntroItem.builder()
                            .id(weather.getId())
                            .text(weather.getText())
                            .build());
                }
                intro.add(monthItems);
            }

            return Result.success(WeatherIntroResponseVO.builder().intro(intro).build());
        } catch (Exception e) {
            log.error("获取天气介绍信息失败", e);
            return Result.error("获取天气介绍信息失败: " + e.getMessage());
        }
    }

    /**
     * 获取有效积温同比数据：优先按 farmId 查询；历史脆李积温记录存放在 farm_id=1（笔误遗留），
     * 当巫山脆李（farmId=7）或脆李类型查询无独立记录时自动回退至脆李积温序列。
     */
    @GetMapping("/accumulated-temperature")
    @ApiOperation(value = "获取积温数据")
    public Result<AccumulatedTemperatureVO> getAccumulatedTemperature(
            @RequestParam(required = false) Integer farmId,
            @RequestParam(required = false) String farmType) {

        log.info("获取积温数据：farmId={}, farmType={}", farmId, farmType);

        try {
            int targetFarmId = (farmId != null && farmId > 0) ? farmId : 7;
            AccumulatedTemperatureVO data = getFarmAccumulatedTemperature(targetFarmId);
            boolean empty = (data.getLast() == null || data.getLast().isEmpty())
                    && (data.getThisYear() == null || data.getThisYear().isEmpty());
            if (empty && targetFarmId != 1) {
                // Historical crisp-plum accumulated temperature dataset is stored under farm_id=1
                data = getFarmAccumulatedTemperature(1);
            }
            return Result.success(data);
        } catch (Exception e) {
            log.error("获取积温数据失败", e);
            return Result.error("获取积温数据失败: " + e.getMessage());
        }
    }

    private AccumulatedTemperatureVO getFarmAccumulatedTemperature(Integer farmId) {
        BigDecimal growthTempThreshold = new BigDecimal("10");
        int currentYear = LocalDate.now().getYear();
        int lastYear = currentYear - 1;

        List<AccumulatedTemperature> lastYearData = accumulatedTemperatureService.getByFarmIdAndYear(farmId, lastYear);
        List<AccumulatedTemperatureVO.TemperatureItem> lastYearItems = accumulate(lastYearData, growthTempThreshold);

        List<AccumulatedTemperature> thisYearData = accumulatedTemperatureService.getByFarmIdAndYear(farmId, currentYear);
        List<AccumulatedTemperatureVO.TemperatureItem> thisYearItems = accumulate(thisYearData, growthTempThreshold);

        return AccumulatedTemperatureVO.builder()
                .last(lastYearItems)
                .thisYear(thisYearItems)
                .build();
    }

    private List<AccumulatedTemperatureVO.TemperatureItem> accumulate(
            List<AccumulatedTemperature> rows, BigDecimal threshold) {
        List<AccumulatedTemperatureVO.TemperatureItem> items = new ArrayList<>();
        for (AccumulatedTemperature temp : rows) {
            BigDecimal daily = temp.getTemperature().subtract(threshold);
            if (daily.compareTo(BigDecimal.ZERO) < 0) {
                daily = BigDecimal.ZERO;
            }
            BigDecimal acc = items.isEmpty() ? daily : items.get(items.size() - 1).getAccTemp().add(daily);
            items.add(AccumulatedTemperatureVO.TemperatureItem.builder()
                    .id(temp.getId())
                    .date(temp.getDate())
                    .accTemp(acc)
                    .build());
        }
        return items;
    }
}