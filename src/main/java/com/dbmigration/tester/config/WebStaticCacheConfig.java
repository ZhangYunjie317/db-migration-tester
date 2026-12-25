package com.dbmigration.tester.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebStaticCacheConfig implements WebMvcConfigurer {

  private static final CacheControl IMMUTABLE_ASSETS_CACHE =
      new CacheControl() {
        @Override
        public String getHeaderValue() {
          return "public, max-age=31536000, immutable";
        }
      };

  @Override
  public void addResourceHandlers(ResourceHandlerRegistry registry) {
    registry
        .addResourceHandler("/assets/**")
        .addResourceLocations("classpath:/static/assets/")
        .setCacheControl(IMMUTABLE_ASSETS_CACHE);

    registry
        .addResourceHandler("/*.html")
        .addResourceLocations("classpath:/static/")
        .setCacheControl(CacheControl.noCache());
  }
}
