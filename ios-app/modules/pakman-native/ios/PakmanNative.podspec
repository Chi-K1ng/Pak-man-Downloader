Pod::Spec.new do |s|
  s.name           = 'PakmanNative'
  s.version        = '2.0.0'
  s.summary        = 'HTTP, downloads, merging and saving for Pak-man Downloader'
  s.license        = 'MIT'
  s.author         = 'Chi-K1ng'
  s.homepage       = 'https://github.com/Chi-K1ng/Pak-man-Downloader'
  s.platforms      = { :ios => '16.4' }
  s.swift_version  = '5.9'
  s.source         = { git: '' }
  s.static_framework = true
  s.dependency 'ExpoModulesCore'
  s.source_files = '*.swift'
  s.frameworks = 'AVFoundation', 'Photos', 'WebKit'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
end
