// 类型定义

export interface Location {
  longitude: number
  latitude: number
}

export interface Attraction {
  poi_id?: string
  name: string
  address: string
  location?: Location
  visit_duration: number
  description: string
  category?: string
  rating?: number
  image_url?: string
  ticket_price?: number
}

export interface Meal {
  type: 'breakfast' | 'lunch' | 'dinner' | 'snack'
  name: string
  address?: string
  location?: Location
  description?: string
  estimated_cost?: number
}

export interface Hotel {
  name: string
  address: string
  location?: Location
  price_range: string
  rating: string
  distance: string
  type: string
  estimated_cost?: number
}

export interface Budget {
  total_attractions: number
  total_hotels: number
  total_meals: number
  total_transportation: number
  total: number
}

export interface DayPlan {
  lodging_cost?: number
  date: string
  day_index: number
  description: string
  transportation: string
  accommodation: string
  hotel?: Hotel
  attractions: Attraction[]
  meals: Meal[]
}

export interface WeatherInfo {
  date: string
  day_weather: string
  night_weather: string
  day_temp: number | null
  night_temp: number | null
  wind_direction: string
  wind_power: string
}

export interface TripPlan {
  city: string
  start_date: string
  end_date: string
  days: DayPlan[]
  weather_info: WeatherInfo[]
  overall_suggestions: string
  budget?: Budget
  warnings?: string[]
  venue_notices?: VenueNotice[]
  venue_evidence?: VenueEvidence[]
  sources?: VenueCitation[]
}

export interface VenueEvidence {
  poi_id: string
  chunk_id: string
  kind?: 'historical_guide'
  title: string
  page?: number
  url: string
}

export interface VenueCitation {
  id: string
  venue_name: string
  title: string
  url: string
  reviewed_on: string
}

export interface VenueNotice {
  date: string
  poi_id: string
  venue_name: string
  kind: 'closed' | 'open' | 'reservation' | 'advisory' | 'uncertain'
  message: string
  source_ids: string[]
}

export interface TripFormData {
  use_memory?: boolean
  city: string
  start_date: string
  end_date: string
  travel_days: number
  transportation: string
  accommodation: string
  preferences: string[]
  free_text_input: string
}

export interface TripPlanResponse {
  history?: { id: string; version: number }
  success: boolean
  message: string
  data?: TripPlan
}

